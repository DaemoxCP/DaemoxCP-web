package org.daemoxcp.web.system;

import org.json.JSONObject;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/**
 * The root part's side of the update with one click (PanelUpdate, ONE-CLICK-UPDATE.md stage 2), ported from DaemoxCP
 * Mail: the program installed at every start, the state read for the page, the button's checks (the version, the
 * reasons for "not now" in their order), the download asked of the work part and what its failure writes for the page,
 * and the start, detached, with exactly the words it must have. Everything in a folder of its own: the real
 * /usr/local/sbin/daemoxcp-web-update, /var/log/daemoxcp-web and /var/db/daemoxcp-web/update-files are never touched,
 * the work part is never asked (a stand-in answers for it), and no update is ever started (the program started here is
 * a stand-in that writes what it received). The download itself: ReleaseDownloadTest.
 *
 * As root on the VM (daemon(8), the owner root:wheel):
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.PanelUpdateTest
 */
public class PanelUpdateTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    /** The code of a "not now", or "none" when the button would be offered: a missing reason is a red check, not a crash. */
    static String code(JSONObject why) {
        return why == null ? "none" : why.optString("code", "none");
    }

    static String run(List<String> cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        p.waitFor(30, TimeUnit.SECONDS);
        return out;
    }

    static String rights(Path p) throws Exception {
        PosixFileAttributes a = Files.readAttributes(p, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        return a.owner().getName() + ":" + a.group().getName() + " " + PosixFilePermissions.toString(a.permissions());
    }

    static Object inode(Path p) throws Exception {
        return Files.getAttribute(p, "unix:ino", LinkOption.NOFOLLOW_LINKS);
    }

    static void waitFor(Path p, int seconds) throws Exception {
        for (int i = 0; i < seconds * 10 && !Files.exists(p); i++) Thread.sleep(100);
    }

    /** The state written for the page once it is no longer the given one (the button's thread has moved on). */
    static Map<String, String> waitState(Path state, String step, int seconds) throws Exception {
        Map<String, String> st = Map.of();
        for (int i = 0; i < seconds * 10; i++) {
            st = PanelUpdate.readStatus(state.resolve(PanelUpdate.STATUS_NAME));
            if (!"running".equals(st.get("state")) || !step.equals(st.get("step"))) return st;
            Thread.sleep(100);
        }
        return st;
    }

    static final PanelUpdate.Conditions CLEAR = new PanelUpdate.Conditions(false, false, null, null, null);

    public static void main(String[] args) throws Exception {
        if (!"root".equals(System.getProperty("user.name"))) {
            System.out.println("SKIP: run as root (owner root:wheel, daemon(8))");
            System.exit(2);
        }
        Path base = Files.createTempDirectory("panel-update-test.");
        Path sbin = Files.createDirectory(base.resolve("sbin"));
        Path state = base.resolve("state");
        PanelUpdate.script = sbin.resolve("daemoxcp-web-update");
        PanelUpdate.stateDir = state;
        PanelUpdate.lock = base.resolve("update.lock");
        PanelUpdate.source = Files.createDirectory(base.resolve("update-files"));
        // The work part is never asked: every test that reaches the download gives its own answer.
        PanelUpdate.download = v -> { throw new IllegalStateException("the work part asked in a test"); };
        List<String> logged = new CopyOnWriteArrayList<>();
        Logger.getLogger(PanelUpdate.class.getName()).addHandler(new Handler() {
            @Override public void publish(LogRecord r) { logged.add(r.getLevel() + " " + r.getMessage()); }
            @Override public void flush() { }
            @Override public void close() { }
        });
        try {
            program(base, sbin, logged);
            stateRead(state);
            button(state);
            download(base, sbin, state, logged);
            launch(base, sbin, state, logged);
        } finally {
            System.clearProperty("daemoxcp.web.update.releases");
            System.clearProperty("daemoxcp.web.update.trustKey");
            run(List.of("rm", "-rf", base.toString()));
        }
        System.out.println(failed == 0 ? "\nALL PASSED" : "\nFAILED: " + failed);
        System.exit(failed == 0 ? 0 : 1);
    }

    // ---------------------------------------------------------------------------------------------------------------

    static void program(Path base, Path sbin, List<String> logged) throws Exception {
        System.out.println("== The program in the jar, installed at every start ==");
        byte[] carried = PanelUpdate.carried();
        byte[] resource;
        try (InputStream in = PanelUpdate.class.getResourceAsStream(PanelUpdate.RESOURCE)) {
            resource = in.readAllBytes();
        }
        String text = new String(carried, StandardCharsets.UTF_8);
        check("the jar carries " + PanelUpdate.RESOURCE + ", a sh script", text.startsWith("#!/bin/sh\n") && java.util.Arrays.equals(carried, resource));
        Path copy = base.resolve("copy.sh");
        Files.write(copy, carried);
        check("sh -n reads it", run(List.of("sh", "-n", copy.toString())).isEmpty());
        boolean ascii = true;
        for (byte b : carried) ascii &= b == '\n' || b == '\t' || (b >= 0x20 && b < 0x7f);
        check("pure printable ASCII: what root runs reads the same in every locale", ascii);
        check("it trusts only the project's public key (the release signing key's public half)",
                text.contains("MCowBQYDK2VwAyEAqyVRBNQWvAPJCBsgKh47187HhHlOu/x0nLzqeFv0WDA=")
                        && text.split("BEGIN PUBLIC KEY", -1).length == 2);
        check("its hand-off folder is the one the work part downloads into",
                text.contains("HANDOFF=" + ReleaseDownload.folder() + "\n"));
        check("the names it reads in the state are the ones it writes, in its order",
                text.contains("printf 'state=%s\\n'") && text.contains("printf 'boot_environment=%s\\n'") && PanelUpdate.KEYS.size() == 10);

        Path target = PanelUpdate.script;
        logged.clear();
        PanelUpdate.ensureAtBoot();
        check("the first start installs it", Files.exists(target) && java.util.Arrays.equals(Files.readAllBytes(target), carried));
        check("root:wheel rwxr-xr-x", rights(target).equals("root:wheel rwxr-xr-x"));
        check("and says DONE once", logged.size() == 1 && logged.get(0).startsWith("INFO [PanelUpdate] DONE: " + target));
        logged.clear();
        PanelUpdate.ensureAtBoot();
        check("the second start finds it right and says nothing (the second start of an update must be silent)", logged.isEmpty());
        check("no temporary file left beside it", listNames(sbin).equals(List.of("daemoxcp-web-update")));

        // An old copy, still open by an update running: the new one arrives with a rename, a new file.
        Files.writeString(target, "#!/bin/sh\necho older program\n");
        Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rwxr-xr-x"));
        Object before = inode(target);
        try (InputStream open = Files.newInputStream(target)) {
            PanelUpdate.ensureAtBoot();
            check("a different copy is rewritten with this jar's", java.util.Arrays.equals(Files.readAllBytes(target), carried));
            check("with a rename: a new file (inode " + before + " -> " + inode(target) + ")", !before.equals(inode(target)));
            check("and whoever had the old one open still reads the old one, whole",
                    new String(open.readAllBytes(), StandardCharsets.UTF_8).equals("#!/bin/sh\necho older program\n"));
        }

        Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rwxrwxrwx"));
        logged.clear();
        PanelUpdate.ensureAtBoot();
        check("rights changed (rwxrwxrwx): put back to rwxr-xr-x", rights(target).equals("root:wheel rwxr-xr-x") && logged.size() == 1);
        run(List.of("chown", "nobody:nobody", target.toString()));
        PanelUpdate.ensureAtBoot();
        check("another owner (nobody): back to root:wheel", rights(target).equals("root:wheel rwxr-xr-x"));

        // A link in its place: replaced by the program, the file it pointed to untouched.
        Path victim = base.resolve("victim");
        Files.writeString(victim, "not to be written\n");
        Files.delete(target);
        Files.createSymbolicLink(target, victim);
        PanelUpdate.ensureAtBoot();
        check("a symbolic link at its place is replaced, not followed",
                Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) && Files.readString(victim).equals("not to be written\n"));

        Path gone = PanelUpdate.script;
        PanelUpdate.script = base.resolve("no-such-folder").resolve("daemoxcp-web-update");
        logged.clear();
        PanelUpdate.ensureAtBoot();
        check("without the folder nothing is created and nothing is said", !Files.exists(PanelUpdate.script.getParent()) && logged.isEmpty());
        PanelUpdate.script = gone;

        String start = Files.readString(Path.of("src/main/java/org/daemoxcp/web/RootPartStart.java"));
        int repairs = start.indexOf("private static void bootRepairs()");
        int ensured = start.indexOf("PanelUpdate.ensureAtBoot();", repairs);
        check("the root part's start installs it among its boot repairs, early (before the sites are drawn)",
                repairs > 0 && ensured > repairs && ensured < start.indexOf("SiteConfig.ensureAtBoot()", repairs)
                        && start.split("PanelUpdate\\.ensureAtBoot\\(\\)", -1).length == 2);
    }

    static List<String> listNames(Path dir) throws Exception {
        try (var s = Files.list(dir)) {
            return s.map(p -> p.getFileName().toString()).sorted().toList();
        }
    }

    // ---------------------------------------------------------------------------------------------------------------

    static void stateRead(Path state) throws Exception {
        System.out.println("== The state the program writes, read for the page ==");
        Files.createDirectories(state);
        Path file = state.resolve(PanelUpdate.STATUS_NAME);
        check("no state: nothing to say", PanelUpdate.readStatus(file).isEmpty());

        Files.writeString(file, "state=done\nstep=done\ncommand=upgrade\nversion=1.0.3\nfrom=1.0.2\nwork=/home/daemoxcp-web-update-x\n"
                + "boot_environment=before-panel-upgrade-x\npid=123\nupdated=2026-12-16T10:00:00Z\nmessage=fine\n"
                + "evil=<script>\nstate=failed\nbroken line\n");
        Map<String, String> m = PanelUpdate.readStatus(file);
        check("the known keys, the first value of each", m.size() == 10 && "done".equals(m.get("state")) && "1.0.3".equals(m.get("version")));
        check("an unknown key and a line without = are left out", !m.containsKey("evil") && !m.containsKey("broken line"));

        Files.write(file, ("state=done\nmessage=caf\u00e9 \u001b[31m\nversion=1.0.3\n").getBytes(StandardCharsets.UTF_8));
        m = PanelUpdate.readStatus(file);
        check("a value with characters outside printable ASCII is left out", !m.containsKey("message") && "1.0.3".equals(m.get("version")));

        Files.writeString(file, "state=done\n" + "message=" + "x".repeat(17000) + "\n");
        check("a file over 16 KB is not read", PanelUpdate.readStatus(file).isEmpty());

        Path real = state.resolve("elsewhere");
        Files.writeString(real, "state=done\nversion=6.6.6\n");
        Files.delete(file);
        Files.createSymbolicLink(file, real);
        check("a link in its place is not followed", PanelUpdate.readStatus(file).isEmpty());
        Files.delete(file);
        Files.delete(real);

        System.out.println("== Running, or interrupted ==");
        Instant now = Instant.now();
        Path fake = state.resolve("daemoxcp-web-update");
        Files.writeString(fake, "sleep 60\n");
        Process alive = new ProcessBuilder("/bin/sh", fake.toString()).start();
        Process other = new ProcessBuilder("/bin/sleep", "60").start();
        try {
            check("running, and its process is the update program: running",
                    PanelUpdate.running(Map.of("state", "running", "pid", String.valueOf(alive.pid())), now));
            check("running, and its pid is another program now: not running",
                    !PanelUpdate.running(Map.of("state", "running", "pid", String.valueOf(other.pid())), now));
        } finally {
            alive.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
            other.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
        }
        check("running, and its process is gone: not running", !PanelUpdate.running(Map.of("state", "running", "pid", String.valueOf(alive.pid())), now));
        check("a pid that is not a number: not running", !PanelUpdate.running(Map.of("state", "running", "pid", "1;2"), now));
        check("just started by the panel (no pid, 10 s ago): running",
                PanelUpdate.running(Map.of("state", "running", "pid", "", "updated", now.minusSeconds(10).toString()), now));
        check("started by the panel 2 minutes ago, no download of this process, never by the program: not running",
                !PanelUpdate.running(Map.of("state", "running", "pid", "", "updated", now.minusSeconds(120).toString()), now));
        check("a start written in the future (a clock that jumped): not running",
                !PanelUpdate.running(Map.of("state", "running", "pid", "", "updated", now.plusSeconds(3600).toString()), now));
        check("no time at all: not running", !PanelUpdate.running(Map.of("state", "running", "pid", ""), now));
        check("done, failed, rolled back: not running", !PanelUpdate.running(Map.of("state", "done", "pid", String.valueOf(ProcessHandle.current().pid())), now));

        Files.writeString(file, "state=running\nstep=first_start\ncommand=upgrade\nversion=1.0.3\nfrom=1.0.2\nwork=/home/daemoxcp-web-update-x\n"
                + "boot_environment=before-panel-upgrade-x\npid=" + alive.pid() + "\nupdated=" + now + "\nmessage=start\n");
        JSONObject st = PanelUpdate.status();
        JSONObject last = st.optJSONObject("last");
        check("the page: a running one whose process is gone is \"interrupted\", at its step",
                !st.getBoolean("running") && last != null && "interrupted".equals(last.optString("state")) && "first_start".equals(last.optString("step")));
        check("the keys as the page reads them (bootEnvironment), the pid not sent",
                "before-panel-upgrade-x".equals(last.optString("bootEnvironment")) && !last.has("pid") && !last.has("boot_environment"));
        check("  every key of the program has its page name, the pid none",
                PanelUpdate.KEYS.stream().allMatch(k -> k.equals("pid") != PanelUpdate.PAGE_NAMES.containsKey(k))
                        && PanelUpdate.PAGE_NAMES.size() == PanelUpdate.KEYS.size() - 1);

        System.out.println("== Cut in the middle, then the panel starts ==");
        String cut = "state=running\nstep=STEP\ncommand=upgrade\nversion=1.0.3\nfrom=1.0.2\nwork=/home/daemoxcp-web-update-x\n"
                + "boot_environment=before-panel-upgrade-x\npid=" + alive.pid() + "\nupdated=" + now + "\nmessage=start\n";
        // The copy of the release the program had no time to remove, beside what is not to be touched.
        PanelUpdate.temporary = Files.createTempDirectory("copies");
        java.nio.file.attribute.FileTime before = java.nio.file.attribute.FileTime.from(java.time.Instant.now().minusSeconds(600));
        Map<String, Boolean> goes = new java.util.LinkedHashMap<>();
        goes.put("daemoxcp-web-update.Ab12Cd", true);
        goes.put("daemoxcp-web-update.today1", false);
        goes.put("daemoxcp-web-update.Ab12Cd-mine", false);
        goes.put("someone.Ab12Cd", false);
        for (int i = 0; i < 8; i++) goes.put("daemoxcp-web-update.Copy0" + i, true);
        for (String n : goes.keySet()) {
            Path f = Files.createDirectories(PanelUpdate.temporary.resolve(n));
            Files.writeString(f.resolve("daemoxcp-web.jar"), "x");
            if (!n.endsWith("today1")) Files.setLastModifiedTime(f, before);
        }
        // Eight that cannot be removed among the ones that can: a folder is read in the disk's order, and one that stays
        // must not keep the others (the whole suite found it on 23/12/2026, the test alone had not).
        List<Path> deep = new java.util.ArrayList<>();
        for (int i = 0; i < 8; i++) {
            Path d = PanelUpdate.temporary.resolve("daemoxcp-web-update.Deep0" + i);
            Files.createDirectories(d.resolve("inside"));
            Files.writeString(d.resolve("inside/kept"), "x");
            Files.setLastModifiedTime(d, before);
            deep.add(d);
        }
        Path aimed = Files.createTempDirectory("aimed");
        Files.writeString(aimed.resolve("kept"), "x");
        Files.setLastModifiedTime(aimed, before);
        Files.createSymbolicLink(PanelUpdate.temporary.resolve("daemoxcp-web-update.Linked"), aimed);
        Files.writeString(file, cut.replace("STEP", "first_start"));
        PanelUpdate.settleInterrupted("1.0.3");
        last = PanelUpdate.status().optJSONObject("last");
        check("  the copy of the release it left is removed, and nothing else: not a newer one, another name, what is behind a link, a folder's folder",
                goes.entrySet().stream().allMatch(e -> Files.exists(PanelUpdate.temporary.resolve(e.getKey()).resolve("daemoxcp-web.jar")) != e.getValue())
                        && goes.entrySet().stream().allMatch(e -> Files.exists(PanelUpdate.temporary.resolve(e.getKey())) != e.getValue())
                        && Files.exists(aimed.resolve("kept")) && deep.stream().allMatch(d -> Files.exists(d.resolve("inside/kept"))));
        // At a boot the clock is set right, and the JVM's own handle does not know its start any more: nobody asks it.
        Path sources = Path.of("src/main/java");
        List<String> asked = new java.util.ArrayList<>();
        if (Files.isDirectory(sources)) try (var all = Files.walk(sources)) {
            for (Path f : all.filter(x -> x.toString().endsWith(".java")).toList())
                if (Files.readString(f).contains("ProcessHandle.current().info()")) asked.add(f.getFileName().toString());
        }
        check("  no class asks the JVM's own handle when it started: " + asked, asked.isEmpty());
        check("the new version is in place and has just started: done, and where it was interrupted is said", last != null && "done".equals(last.optString("state"))
                && last.optString("message").contains("interrupted at first_start"));
        check("  what is needed to go back stays named", last != null && "before-panel-upgrade-x".equals(last.optString("bootEnvironment"))
                && "/home/daemoxcp-web-update-x".equals(last.optString("work")));
        Files.writeString(file, cut.replace("STEP", "copy"));
        PanelUpdate.settleInterrupted("1.0.2");
        last = PanelUpdate.status().optJSONObject("last");
        check("the version from before starts: the update did not go ahead, nothing was changed", last != null && "failed".equals(last.optString("state"))
                && "copy".equals(last.optString("step")) && last.optString("message").contains("nothing was changed"));
        for (String[] c : new String[][]{{cut.replace("STEP", "rollback"), "1.0.2", "a way back cut in the middle"},
                {cut.replace("STEP", "swap"), "9.9.9", "a version that is neither of the two"},
                {cut.replace("STEP", "swap").replace("state=running", "state=done"), "1.0.3", "an update that had ended"},
                {cut.replace("STEP", "download").replaceAll("pid=[0-9]+", "pid="), "1.0.2", "the panel's own download (no pid)"}}) {
            Files.writeString(file, c[0]);
            PanelUpdate.settleInterrupted(c[1]);
            check("  left as it is: " + c[2], Files.readString(file).equals(c[0]));
        }
        // An update cut and begun again at once: the state is the second's, and the first one's copy has nobody but the start.
        Path old = PanelUpdate.temporary.resolve("daemoxcp-web-update.Old001"), fresh = PanelUpdate.temporary.resolve("daemoxcp-web-update.New001");
        for (Path d : List.of(old, fresh)) {
            Files.createDirectories(d);
            Files.writeString(d.resolve("daemoxcp-web.jar"), "x");
            Files.setLastModifiedTime(d, java.nio.file.attribute.FileTime.from(java.time.Instant.now().minusSeconds(d == old ? 7200 : 1800)));
        }
        Process still = new ProcessBuilder("/bin/sh", fake.toString()).start();
        try {
            String live = cut.replace("STEP", "first_start").replaceAll("pid=[0-9]+", "pid=" + still.pid());
            Files.writeString(file, live);
            PanelUpdate.settleInterrupted("1.0.3");
            check("  the first start the program itself makes: its state is its own", Files.readString(file).equals(live));
            check("  and the copies of an earlier one stay while it works", Files.isDirectory(old) && Files.isDirectory(fresh));
        } finally {
            still.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
        }
        Files.writeString(file, cut.replace("STEP", "done").replace("state=running", "state=done"));
        PanelUpdate.settleInterrupted("1.0.3");
        check("  nothing at work: at any start the copies of an hour ago go, those of now stay", !Files.exists(old) && Files.isDirectory(fresh));

        Files.writeString(file, "state=failed\nstep=download\ncommand=upgrade\nversion=1.0.3\nfrom=1.0.2\nwork=\nboot_environment=\npid=\n"
                + "updated=" + now + "\nmessage=download failed: http_503 daemoxcp-web.jar\n");
        last = PanelUpdate.status().optJSONObject("last");
        check("a download that failed: its reason and file for the page to say in words",
                last != null && "http_503".equals(last.optString("downloadError")) && "daemoxcp-web.jar".equals(last.optString("downloadFile")));
        Files.writeString(file, "state=failed\nstep=download\nmessage=download failed: <img src=x> daemoxcp-web.jar\n");
        last = PanelUpdate.status().optJSONObject("last");
        check("  a message of another shape gives no reason (the page shows the plain failure)", last != null && !last.has("downloadError"));
        Files.writeString(file, "state=failed\nstep=checks\nmessage=download failed: network\n");
        last = PanelUpdate.status().optJSONObject("last");
        check("  and only for the download's step", last != null && !last.has("downloadError"));
        Files.delete(file);
    }

    // ---------------------------------------------------------------------------------------------------------------

    static void button(Path state) throws Exception {
        System.out.println("== The button: not now, and why ==");
        JSONObject newest = new JSONObject().put("version", "9.9.9").put("current", "1.0.2");
        Path script = PanelUpdate.script;
        PanelUpdate.conditions = () -> CLEAR;
        check("an update running: not now (running)", "running".equals(code(PanelUpdate.notNow(true, newest))));
        check("nothing newer: not now (nothing_newer)", "nothing_newer".equals(code(PanelUpdate.notNow(false, null))));
        PanelUpdate.script = state.resolve("missing");
        check("the program not installed: not now (not_installed)", "not_installed".equals(code(PanelUpdate.notNow(false, newest))));
        PanelUpdate.script = script;
        String daemon = PanelUpdate.daemon;
        PanelUpdate.daemon = state.resolve("no-daemon").toString();
        check("no daemon(8): not now (no_daemon)", "no_daemon".equals(code(PanelUpdate.notNow(false, newest))));
        PanelUpdate.daemon = daemon;
        check("nothing in the way: it can start", PanelUpdate.notNow(false, newest) == null);

        String job = "Database deletion (db-17)";
        PanelUpdate.conditions = () -> new PanelUpdate.Conditions(true, true, "it does not answer", "a symbolic link", job);
        check("a server restart scheduled (or its state unknown): not now (restart), first of the panel's own reasons",
                "restart".equals(code(PanelUpdate.notNow(false, newest))));
        PanelUpdate.conditions = () -> new PanelUpdate.Conditions(false, true, "it does not answer", "a symbolic link", job);
        check("a FreeBSD version jump half way: not now (jump)", "jump".equals(code(PanelUpdate.notNow(false, newest))));
        PanelUpdate.conditions = () -> new PanelUpdate.Conditions(false, false, "it does not answer", "a symbolic link", job);
        JSONObject why = PanelUpdate.notNow(false, newest);
        check("the work part not available (nobody would download): not now (work_part), with its reason",
                "work_part".equals(code(why)) && "it does not answer".equals(why == null ? null : why.optString("detail")));
        PanelUpdate.conditions = () -> new PanelUpdate.Conditions(false, false, null, "a symbolic link", job);
        why = PanelUpdate.notNow(false, newest);
        check("the hand-off folder not usable: not now (handoff), with its reason",
                "handoff".equals(code(why)) && "a symbolic link".equals(why == null ? null : why.optString("detail")));
        PanelUpdate.conditions = () -> new PanelUpdate.Conditions(false, false, null, null, job);
        why = PanelUpdate.notNow(false, newest);
        check("a job of the panel running (RunningWork): not now (busy), naming it", "busy".equals(code(why)) && job.equals(why == null ? null : why.optString("detail")));
        PanelUpdate.conditions = () -> new PanelUpdate.Conditions(false, false, null, null, "x".repeat(5000));
        why = PanelUpdate.notNow(false, newest);
        check("  a detail is cut at 300 characters", why != null && why.optString("detail").length() == 300);
        int[] asked = {0};
        PanelUpdate.conditions = () -> { asked[0]++; return CLEAR; };
        PanelUpdate.notNow(true, newest);
        PanelUpdate.notNow(false, null);
        check("the panel's conditions are not asked when an update runs or nothing is newer (the page asks every 3 s)", asked[0] == 0);
        PanelUpdate.conditions = () -> CLEAR;

        System.out.println("== The button: the version ==");
        List<String> downloads = new CopyOnWriteArrayList<>();
        PanelUpdate.download = v -> { downloads.add(v); return new JSONObject().put("ok", false).put("error", "network"); };
        boolean refused = true;
        for (String bad : new String[]{"", "latest", "1.0", "1.0.3; touch /tmp/x", "1.0.3 --source /tmp", "--source", "../../1.0.3",
                "1.0.3\n", "v1.0.3", "1.0.3-", "1.0.3-" + "a".repeat(19), "123456.0.0", null}) {
            JSONObject r = PanelUpdate.start(bad, newest);
            if (r.optBoolean("success") || !"bad_version".equals(r.optString("error"))) { refused = false; System.out.println("    not refused: " + bad); }
        }
        check("a version that is not one is refused before anything (bad_version): no option, no path, no line break", refused);
        JSONObject r = PanelUpdate.start("9.9.9");
        check("a version the release check did not find newer is refused (not_newest)", !r.optBoolean("success") && "not_newest".equals(r.optString("error")));
        r = PanelUpdate.start("9.9.8", newest);
        check("a version other than the newest found is refused (not_newest)", !r.optBoolean("success") && "not_newest".equals(r.optString("error")));
        r = PanelUpdate.start("9.9.10", newest);
        check("a newer one than the newest found too (not_newest)", !r.optBoolean("success") && "not_newest".equals(r.optString("error")));
        PanelUpdate.conditions = () -> new PanelUpdate.Conditions(false, false, null, null, "SQL import (imp-3)");
        r = PanelUpdate.start("9.9.9", newest);
        check("the newest found passes, then notNow decides (busy here: " + r.optString("error") + ")",
                !r.optBoolean("success") && "busy".equals(r.optString("error")));
        PanelUpdate.conditions = () -> CLEAR;
        check("nothing was written for the page, and the work part was never asked",
                !Files.exists(state.resolve(PanelUpdate.STATUS_NAME)) && downloads.isEmpty());
        JSONObject st = PanelUpdate.status();
        check("status: installed, nothing to install here (no release check in this test)",
                st.getBoolean("installed") && !st.getBoolean("canInstall") && "nothing_newer".equals(st.optString("notNow")));

        System.out.println("== The test server's options ==");
        System.clearProperty("daemoxcp.web.update.releases");
        System.clearProperty("daemoxcp.web.update.trustKey");
        check("a real server: none", PanelUpdate.testRelease() == null);
        System.setProperty("daemoxcp.web.update.releases", "http://127.0.0.1:8099/releases/");
        check("only the address: none (both, or nothing)", PanelUpdate.testRelease() == null);
        System.clearProperty("daemoxcp.web.update.releases");
        System.setProperty("daemoxcp.web.update.trustKey", "/var/tmp/key.pem");
        check("only the key: none", PanelUpdate.testRelease() == null);
        System.setProperty("daemoxcp.web.update.releases", "http://127.0.0.1:8099/releases/");
        PanelUpdate.TestRelease t = PanelUpdate.testRelease();
        check("the address and the key: both", t != null && "http://127.0.0.1:8099/releases/".equals(t.releases()) && "/var/tmp/key.pem".equals(t.trustKey()));
        System.clearProperty("daemoxcp.web.update.releases");
        System.clearProperty("daemoxcp.web.update.trustKey");
        String work = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/WorkPart.java"));
        check("the work part's command line carries root's -Ddaemoxcp.web.* options: it reads the same test address",
                work.contains("a.startsWith(\"-Ddaemoxcp.web.\")"));
        // The live round of 18/12/2026: the page sent the release as "version", a file's fingerprint for the web part's
        // gate (RootGate.STRICT), which refused it before root. The page, the handler and the gate name it the same.
        String page = Files.readString(Path.of("src/main/resources/assets/pages/updates.js"));
        String handler = Files.readString(Path.of("src/main/java/org/daemoxcp/web/handlers/system/SystemRelease.java"));
        String gate = Files.readString(Path.of("src/main/java/org/daemoxcp/web/webserver/RootGate.java"));
        check("the page sends the release as \"release\", the field the handler reads and the gate knows",
                page.contains("sysApi('panel_update_start', { release: version, confirm: 'INSTALL' })")
                        && handler.contains("req.optString(\"release\", \"\")") && gate.contains("Map.entry(\"release\", shape("));
    }

    // ---------------------------------------------------------------------------------------------------------------

    static void download(Path base, Path sbin, Path state, List<String> logged) throws Exception {
        System.out.println("== The download, asked of the work part ==");
        JSONObject newest = new JSONObject().put("version", "9.9.9").put("current", "1.0.2");
        Path file = state.resolve(PanelUpdate.STATUS_NAME);
        CountDownLatch answer = new CountDownLatch(1);
        List<String> asked = new CopyOnWriteArrayList<>();
        PanelUpdate.download = v -> {
            asked.add(v);
            try {
                answer.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new JSONObject().put("ok", false).put("error", "not_found").put("file", "daemoxcp-web.jar");
        };
        logged.clear();
        JSONObject r = PanelUpdate.start("9.9.9", newest);
        check("the button answers at once, the download going on", r.optBoolean("success") && "9.9.9".equals(r.optString("version")));
        Map<String, String> st = PanelUpdate.readStatus(file);
        check("meanwhile the page reads: running, download, 9.9.9 from 1.0.2, no pid",
                "running".equals(st.get("state")) && "download".equals(st.get("step")) && "9.9.9".equals(st.get("version"))
                        && "1.0.2".equals(st.get("from")) && "".equals(st.get("pid")));
        for (int i = 0; i < 50 && asked.isEmpty(); i++) Thread.sleep(100);
        check("the work part is asked for that version", asked.equals(List.of("9.9.9")));
        // The download outlives STARTING: the state stays running because this process is downloading.
        Files.writeString(file, Files.readString(file).replaceFirst("updated=[^\n]*", "updated=" + Instant.now().minusSeconds(600)));
        JSONObject status = PanelUpdate.status();
        check("a download longer than a minute is still running (this process downloads), the button not offered",
                status.getBoolean("running") && !status.getBoolean("canInstall") && "running".equals(status.optString("notNow")));
        r = PanelUpdate.start("9.9.9", newest);
        check("a second press meanwhile: refused (running)", !r.optBoolean("success") && "running".equals(r.optString("error")));
        String busy = RunningWork.first();
        check("a server restart waits for it (RunningWork: " + busy + ")", busy != null && busy.contains("Panel update to 9.9.9"));
        answer.countDown();
        st = waitState(state, "download", 10);
        check("the download failed: the page reads failed, at the download, with the reason and the file",
                "failed".equals(st.get("state")) && "download".equals(st.get("step"))
                        && "download failed: not_found daemoxcp-web.jar".equals(st.get("message")));
        status = PanelUpdate.status();
        check("  no longer running, the button back", !status.getBoolean("running") && "not_found".equals(status.getJSONObject("last").optString("downloadError")));
        check("  the log says it as a failure, nothing installed",
                logged.stream().anyMatch(l -> l.startsWith("WARNING [PanelUpdate] The release 9.9.9 was not downloaded: not_found (daemoxcp-web.jar)")));
        check("  no restart waits any more", RunningWork.first() == null || !RunningWork.first().contains("Panel update"));
        check("  and the program was never started", logged.stream().noneMatch(l -> l.contains("handed to")));

        Function<String, JSONObject> strange = v -> new JSONObject().put("ok", false).put("error", "<img src=x onerror=1>").put("file", "../../etc/passwd");
        PanelUpdate.download = strange;
        PanelUpdate.start("9.9.9", newest);
        st = waitState(state, "download", 10);
        check("an answer outside the closed list: written as network, no file named", "download failed: network".equals(st.get("message")));
        PanelUpdate.download = v -> new JSONObject().put("ok", false).put("error", "work_part");
        PanelUpdate.start("9.9.9", newest);
        st = waitState(state, "download", 10);
        check("the work part not answering: written as work_part", "download failed: work_part".equals(st.get("message")));
        PanelUpdate.download = v -> new JSONObject().put("success", true);
        PanelUpdate.start("9.9.9", newest);
        st = waitState(state, "download", 10);
        check("an answer without ok: true is a failure, never a start", "failed".equals(st.get("state")) && "download".equals(st.get("step")));

        System.out.println("== Downloaded: the program started, or why not ==");
        String daemon = PanelUpdate.daemon;
        PanelUpdate.daemon = "/usr/bin/false";
        PanelUpdate.download = v -> new JSONObject().put("ok", true);
        logged.clear();
        PanelUpdate.start("9.9.9", newest);
        st = waitState(state, "download", 10);
        st = waitState(state, "files", 30);
        check("daemon(8) refusing (exit 1): failed, at the program's start, with daemon's answer",
                "failed".equals(st.get("state")) && "files".equals(st.get("step"))
                        && st.getOrDefault("message", "").startsWith("the update program could not be started: /usr/bin/false exited 1"));
        check("  said as a failure in the log", logged.stream().anyMatch(l -> l.startsWith("WARNING [PanelUpdate] Cannot start the update program for 9.9.9")));
        PanelUpdate.daemon = daemon;
    }

    // ---------------------------------------------------------------------------------------------------------------

    static void launch(Path base, Path sbin, Path state, List<String> logged) throws Exception {
        System.out.println("== The start: detached, with exactly its words ==");
        Path out = base.resolve("received");
        // The stand-in: what it was given, where it runs, and whether it shares the panel's session.
        Path standIn = sbin.resolve("daemoxcp-web-update");
        Files.writeString(standIn, "#!/bin/sh\n"
                + "for a in \"$@\"; do printf 'arg=%s\\n' \"$a\"; done > " + out + ".tmp\n"
                + "printf 'state=%s\\nlock=%s\\n' \"$DAEMOXCP_WEB_UPDATE_STATE\" \"$DAEMOXCP_WEB_UPDATE_LOCK\" >> " + out + ".tmp\n"
                + "printf 'session=%s\\n' \"$(ps -o sess= -p $$ | tr -d ' ')\" >> " + out + ".tmp\n"
                + "printf 'tty=%s\\n' \"$(ps -o tty= -p $$ | tr -d ' ')\" >> " + out + ".tmp\n"
                + "printf 'pwd=%s\\n' \"$(pwd)\" >> " + out + ".tmp\n"
                + "printf 'envpwd=%s\\n' \"${PWD:-}\" >> " + out + ".tmp\n"
                + "printf 'umask=%s\\n' \"$(umask)\" >> " + out + ".tmp\n"
                + "echo 'the output goes to the log'\n"
                + "mv " + out + ".tmp " + out + "\n");
        Files.setPosixFilePermissions(standIn, PosixFilePermissions.fromString("rwxr-xr-x"));

        JSONObject newest = new JSONObject().put("version", "9.9.9").put("current", "1.0.2");
        PanelUpdate.download = v -> new JSONObject().put("ok", true);
        logged.clear();
        // A log per second: the start above (daemon refusing) may have taken this second's name.
        Thread.sleep(1100);
        JSONObject r = PanelUpdate.start("9.9.9", newest);
        waitFor(out, 30);
        Map<String, String> st = PanelUpdate.readStatus(state.resolve(PanelUpdate.STATUS_NAME));
        check("downloaded: the button's thread starts the program (" + r + ")", r.optBoolean("success") && Files.exists(out));
        check("  and writes the program's first step for the page, running without a pid until the program writes its own",
                "running".equals(st.get("state")) && "files".equals(st.get("step")) && "".equals(st.get("pid")));
        check("  so the button is not offered meanwhile", PanelUpdate.status().getBoolean("running"));
        List<String> got = Files.exists(out) ? Files.readAllLines(out) : List.of();
        check("the program is started with its words: upgrade --source <the hand-off folder> --version 9.9.9",
                got.stream().filter(l -> l.startsWith("arg=")).toList().equals(List.of("arg=upgrade", "arg=--source",
                        "arg=" + PanelUpdate.source, "arg=--version", "arg=9.9.9")));
        check("its state folder and lock are the panel's (here the test's)",
                got.contains("state=" + state) && got.contains("lock=" + PanelUpdate.lock));
        String mySession = run(List.of("ps", "-o", "sess=", "-p", String.valueOf(ProcessHandle.current().pid()))).trim();
        String session = got.stream().filter(l -> l.startsWith("session=")).findFirst().orElse("session=?").substring(8);
        check("in a session of its own (daemon -f), not the panel's: stopping the panel does not stop it",
                !session.isEmpty() && !"?".equals(session) && !session.equals(mySession));
        // sh(1) sets PWD itself at its start, to its folder when what it inherits is not that folder: "/" here, or
        // nothing; never the panel's folder.
        check("without a terminal, from /, without the panel's PWD (" + got.stream().filter(l -> l.startsWith("envpwd=")).findFirst().orElse("?") + ")",
                got.contains("tty=-") && got.contains("pwd=/") && (got.contains("envpwd=") || got.contains("envpwd=/")));
        check("with the children's umask (022, Shell.start): the program sets its own 077", got.contains("umask=0022"));
        Path log = null;
        try (var s = Files.list(state)) {
            log = s.filter(p -> p.getFileName().toString().matches("panel-update-[0-9-]+\\.log")).sorted().reduce((a, b) -> b).orElse(null);
        }
        for (int i = 0; log != null && i < 50 && !Files.readString(log).contains("the output goes to the log"); i++) Thread.sleep(100);
        check("its output in " + (log == null ? "?" : log.getFileName()) + ", root's only (rw-------)",
                log != null && Files.readString(log).contains("the output goes to the log") && rights(log).endsWith("rw-------"));
        check("the state folder is root's only (rwx------)", rights(state).endsWith("rwx------"));
        check("the log says it was handed over", logged.stream().anyMatch(l -> l.startsWith("INFO [PanelUpdate] Update to 9.9.9 handed to " + PanelUpdate.script)));
        check("no test option on a real server", logged.stream().noneMatch(l -> l.contains("Test release")));
        check("no warning on the way (the program stops at any warning of a start)", logged.stream().noneMatch(l -> l.startsWith("WARNING")));

        System.setProperty("daemoxcp.web.update.releases", "http://127.0.0.1:8099/releases/");
        System.setProperty("daemoxcp.web.update.trustKey", "/var/tmp/key.pem");
        Files.delete(out);
        Thread.sleep(1100);
        PanelUpdate.launch("9.9.9");
        waitFor(out, 20);
        got = Files.exists(out) ? Files.readAllLines(out) : List.of();
        check("a test server: the key passed, after its words",
                got.stream().filter(l -> l.startsWith("arg=")).toList().equals(List.of("arg=upgrade", "arg=--source",
                        "arg=" + PanelUpdate.source, "arg=--version", "arg=9.9.9", "arg=--trust-key", "arg=/var/tmp/key.pem")));
        check("and the panel's log says so", logged.stream().anyMatch(l -> l.startsWith("INFO [PanelUpdate] Test release: from http://127.0.0.1:8099/releases/")));
        System.clearProperty("daemoxcp.web.update.releases");
        System.clearProperty("daemoxcp.web.update.trustKey");

        System.out.println("== The old logs ==");
        for (int i = 0; i < 12; i++) Files.writeString(state.resolve(String.format("panel-update-2026-01-%02d-000000.log", i + 1)), "old\n");
        Files.writeString(state.resolve("panel-update-notes.txt"), "kept\n");
        PanelUpdate.prune();
        try (var s = Files.list(state)) {
            List<String> logs = s.map(p -> p.getFileName().toString()).filter(n -> n.startsWith("panel-update-2")).sorted().toList();
            List<String> today = new ArrayList<>(logs);
            today.removeIf(l -> l.startsWith("panel-update-2026-01-"));
            check("the newest " + PanelUpdate.KEEP + " logs are kept (today's starts among them), the older ones go",
                    logs.size() == PanelUpdate.KEEP && today.size() >= 2);
            check("the oldest went", !logs.contains("panel-update-2026-01-01-000000.log") && logs.contains("panel-update-2026-01-12-000000.log"));
        }
        check("a file with another name is not touched", Files.exists(state.resolve("panel-update-notes.txt")));
    }
}
