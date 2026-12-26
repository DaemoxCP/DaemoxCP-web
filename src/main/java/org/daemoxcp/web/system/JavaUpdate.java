package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.util.ProcessStop;
import org.daemoxcp.web.util.Shell;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * The update of the Java this panel runs on: the last step of "Update everything" (24/12/2026; DaemoxCP Mail's
 * JavaUpdate).
 *
 * <p>Until then the panel held that package back and said why: replaced under the running panel, its files no longer
 * match the JVM in memory, no command starts any more, and the package stays without protection. So the panel does not
 * replace it: it checks and downloads, writes what was approved in {@code DIR/plan}, and hands it to
 * {@value #RESOURCE}, a sh program this jar carries, installed at every start as {@code /usr/local/sbin/daemoxcp-web-java}
 * and started detached with daemon(8). The program waits for the job's turn to be free, stops the panel and what else
 * runs on that Java (Kafka, Kafka Connect, the sites' FTP), changes the package, tries the new Java, puts the old one
 * back if it does not work or if a service does not answer on it, protects the package again and starts everything.
 *
 * <p>Where it is goes into {@code DIR/status}, read by the page before and after the panel's restart; its log is one of
 * the panel's jobs' (JobJournal). DIR is in the boot environment, as the package is: a server gone back to an older
 * one finds there what that one knew.
 *
 * <p>An update cut in the middle never stays so: the program puts itself in order if its work is killed, a step of the
 * server's start does it before Kafka and the panel if the power went away, and {@link #settle} asks for it if neither
 * could.
 */
public final class JavaUpdate {

    private static final Logger LOGGER = Logger.getLogger(JavaUpdate.class.getName());

    private JavaUpdate() {}

    private static final Pattern WORD = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._,+~-]{0,127}");
    private static final Pattern PATH = Pattern.compile("/[A-Za-z0-9._/+-]{1,250}");

    /** The program inside the jar. */
    static final String RESOURCE = "/upgrade/daemoxcp-web-java.sh";

    /** Where it is installed: root's. The tests move it. */
    static Path script = Path.of("/usr/local/sbin/daemoxcp-web-java");

    /** The plan, the state, the package of before: root's alone. The tests move it. */
    static Path dir = Path.of(RcService.DATA_DIR + "/java-update");

    /** daemon(8) of the base system. */
    static String daemon = "/usr/sbin/daemon";

    /** The type of its log among the panel's jobs. */
    public static final String JOB_TYPE = "java_update";

    /** The keys of the state, as the program writes them; nothing else is read. */
    static final List<String> KEYS = List.of("state", "step", "reason", "detail", "package", "from", "to", "pid",
            "started", "updated", "log");

    /** The states, the steps and the reasons the program writes: the page has the words of each. */
    static final Set<String> STATES = Set.of("running", "done", "unchanged", "back", "failed");
    static final Set<String> STEPS = Set.of("turn", "checks", "keep", "stop", "install", "test", "start", "back", "finish", "end");
    static final Set<String> REASONS = Set.of("busy", "plan", "space", "other_java", "port", "copy", "not_stopped", "not_started",
            "install", "broken", "services", "no_java", "unprotected", "interrupted", "signal");

    /**
     * How long a "running" without its process counts as such: the program writes its own state within a second of its
     * start.
     */
    static final Duration STARTING = Duration.ofSeconds(60);

    /** For how long the page says how the last one ended: one that went well, and one that did not. */
    static final Duration TOLD_DONE = Duration.ofHours(1), TOLD = Duration.ofDays(3);

    /** What the program needs free: twice the Java's folder and half a gigabyte, as it checks itself. In KB. */
    static final long SPARE_KB = 512 * 1024;

    /** The programs of others on this Java, asked of the program ("others"): the users they run as. The tests replace it. */
    static java.util.function.Supplier<List<String>> strangers = () -> {
        Shell.Result r = Shell.run(Duration.ofSeconds(60), "/bin/sh", script.toString(), "others", home().toString(), RcService.jarPath());
        // What cannot be asked now is asked again by the program itself, before it stops anything.
        return r.success() ? r.output().lines().map(String::trim).filter(u -> WORD.matcher(u).matches()).toList() : List.of();
    };

    /** The services that can run on this Java besides the panel, as rc.d calls them. */
    static final List<String> OTHER_SERVICES = List.of("kafka", "kafka_connect", FtpJail.NAME);

    private static boolean watched;
    private static boolean finishAsked;

    // ===================== at the panel's start =====================

    /**
     * The program installed, or rewritten when it is not this jar's; the update named among the jobs a server's restart
     * waits for. Only as root.
     */
    public static synchronized void ensureAtBoot() {
        if (!"root".equals(System.getProperty("user.name"))) return;
        if (!watched) {
            watched = true;
            RunningWork.watch(JavaUpdate::runningWork);
        }
        try {
            if (Files.isDirectory(script.getParent()) && PanelUpdate.install(script, carried()))
                LOGGER.info("[JavaUpdate] DONE: " + script + " updates the Java this panel runs on, with the panel stopped");
        } catch (IOException | RuntimeException e) {
            LOGGER.warning("[JavaUpdate] Cannot install " + script + ": " + e.getMessage());
        }
    }

    static byte[] carried() throws IOException {
        try (InputStream in = JavaUpdate.class.getResourceAsStream(RESOURCE)) {
            if (in == null) throw new IOException(RESOURCE + " is not in the jar");
            return in.readAllBytes();
        }
    }

    /**
     * An update whose process is gone without having written how it ended: the program is asked, once for each start of
     * the panel, to put it in order. It stops nothing if Java is whole. Called by the watch of the package jobs, so not
     * in the first half minute.
     */
    static synchronized void settle() {
        Map<String, String> st = read();
        if (finishAsked || !"running".equals(st.get("state")) || running(st, Instant.now()) || !Files.isExecutable(script)) return;
        finishAsked = true;
        LOGGER.warning("[JavaUpdate] The update of " + st.getOrDefault("package", "Java") + " was cut in the middle (at: "
                + st.getOrDefault("step", "?") + "): " + script + " finish puts it in order");
        try {
            launch("finish", logOf(st));
        } catch (IOException | RuntimeException e) {
            LOGGER.warning("[JavaUpdate] Cannot start " + script + " finish: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ===================== where it is =====================

    static Path statusFile() { return dir.resolve("status"); }

    /** The last state written, only the known keys with printable values; empty if there is none. */
    static Map<String, String> read() {
        Map<String, String> m = new LinkedHashMap<>();
        try {
            Path f = statusFile();
            if (!Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS) || Files.size(f) > 16 * 1024) return m;
            for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
                int eq = line.indexOf('=');
                if (eq > 0 && KEYS.contains(line.substring(0, eq)) && line.substring(eq + 1).matches("[\\x20-\\x7E]{0,300}"))
                    m.putIfAbsent(line.substring(0, eq), line.substring(eq + 1));
            }
        } catch (IOException | java.io.UncheckedIOException e) {
            return new LinkedHashMap<>();
        }
        return m;
    }

    /** Is an update of this Java under way? */
    public static boolean running() { return running(read(), Instant.now()); }

    /** "running", and its process there; or written by the panel just now, without a process yet. */
    static boolean running(Map<String, String> st, Instant now) {
        if (!"running".equals(st.get("state"))) return false;
        String pid = st.getOrDefault("pid", "");
        if (!pid.isEmpty()) return alive(pid);
        Instant at = instant(st.get("updated"));
        return at != null && !at.isAfter(now.plusSeconds(5)) && at.plus(STARTING).isAfter(now);
    }

    private static boolean alive(String pid) {
        if (!pid.matches("[0-9]{1,10}")) return false;
        return ProcessHandle.of(Long.parseLong(pid)).filter(ProcessHandle::isAlive)
                .map(h -> h.info().commandLine().map(c -> c.contains("daemoxcp-web-java")).orElse(true)).orElse(false);
    }

    private static Instant instant(String s) {
        try { return s == null ? null : Instant.parse(s); }
        catch (DateTimeParseException e) { return null; }
    }

    private static String runningWork() {
        Map<String, String> st = read();
        return running(st, Instant.now())
                ? RunningWork.described("Update of the panel's Java to " + st.getOrDefault("to", "?"), st.getOrDefault("step", "")) : null;
    }

    /**
     * For the page: null if there is none to tell any more; otherwise whether it is under way, its step, how it ended
     * and why, the versions, and its log while it runs or if it did not end well.
     */
    public static JSONObject last() {
        Map<String, String> st = read();
        Instant now = Instant.now(), at = instant(st.get("updated"));
        if (at == null || !STATES.contains(st.get("state"))) return null;
        boolean runs = running(st, now);
        String state = !runs && "running".equals(st.get("state")) ? "interrupted" : st.get("state");
        boolean well = "done".equals(state) && st.getOrDefault("reason", "").isEmpty();
        if (!runs && at.plus(well ? TOLD_DONE : TOLD).isBefore(now)) return null;
        JSONObject r = new JSONObject().put("running", runs).put("state", state)
                .put("step", STEPS.contains(st.getOrDefault("step", "")) ? st.get("step") : "")
                .put("reason", REASONS.contains(st.getOrDefault("reason", "")) ? st.get("reason") : "")
                .put("detail", st.getOrDefault("detail", "").trim()).put("package", st.getOrDefault("package", ""))
                .put("from", st.getOrDefault("from", "")).put("to", st.getOrDefault("to", "")).put("updatedUtc", st.get("updated"));
        if (!well) r.put("log", tail(logOf(st)));
        return r;
    }

    /** Its log, if the state names one of the panel's jobs' logs; otherwise null. */
    private static Path logOf(Map<String, String> st) {
        String log = st.getOrDefault("log", "");
        if (log.isEmpty()) return null;
        Path f = Path.of(log).normalize();
        return JobJournal.dir.normalize().equals(f.getParent()) && JobJournal.NAME.matcher(f.getFileName().toString()).matches() ? f : null;
    }

    /** The end of it, at most 60 KB. */
    private static String tail(Path log) {
        if (log == null) return "";
        try {
            byte[] all = Files.readAllBytes(log);
            int from = Math.max(0, all.length - 60_000);
            return new String(all, from, all.length - from, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }

    // ===================== before the step =====================

    /** What the panel itself must let happen: the parts the tests replace. */
    record Conditions(boolean restartScheduled, boolean jumpHalfWay, boolean panelUpdate, long freeKb, long neededKb) {}

    static java.util.function.Supplier<Conditions> conditions = () -> {
        RestartLock.State restart = RestartLock.current();
        Path home = home();
        long size = number(Shell.runShellWith(Duration.ofSeconds(60), "du -sk \"$1\" 2>/dev/null | cut -f1", home.toString()).outputTrim());
        return new Conditions(restart.scheduled() || !restart.known(), VersionJump.halfWay(),
                PanelUpdate.running(PanelUpdate.readStatus(PanelUpdate.stateDir.resolve(PanelUpdate.STATUS_NAME)), Instant.now()),
                Math.min(free(home), free(Path.of(RcService.DATA_DIR))), size * 2 + SPARE_KB);
    };

    /** Why this Java cannot be updated now, in the reader's language, or null. */
    public static String notNow() {
        if (!Files.isExecutable(script)) return I18n.tr("server.java.noScript", Map.of("file", String.valueOf(script)));
        if (!new File(daemon).canExecute()) return I18n.tr("server.java.noDaemon", Map.of("file", daemon));
        if (running()) return I18n.tr("server.java.running");
        Conditions c = conditions.get();
        if (c.restartScheduled()) return I18n.tr("server.java.restart");
        if (c.jumpHalfWay()) return I18n.tr("server.java.jump");
        if (c.panelUpdate()) return I18n.tr("server.java.panelUpdate");
        if (c.freeKb() < c.neededKb()) return I18n.tr("server.java.space",
                Map.of("needed", String.valueOf(c.neededKb() / 1024), "free", String.valueOf(c.freeKb() / 1024)));
        List<String> users = strangers.get();
        return users.isEmpty() ? null : I18n.tr("server.java.otherPrograms", Map.of("users", String.join(", ", users)));
    }

    /** The folder of the Java this panel runs on. */
    static Path home() { return Path.of(System.getProperty("java.home", "")); }

    private static long free(Path p) {
        try { return Files.getFileStore(p).getUsableSpace() / 1024; }
        catch (IOException e) { return 0; }
    }

    private static long number(String s) { return s.matches("[0-9]{1,15}") ? Long.parseLong(s) : 0; }

    /** What stops with the panel, and starts again after it: the ones running now. */
    public static List<String> servicesWithIt() {
        List<String> out = new ArrayList<>();
        for (String s : OTHER_SERVICES)
            if (Shell.run(Duration.ofSeconds(20), "/usr/sbin/service", s, "onestatus").success()) out.add(s);
        return out;
    }

    /**
     * The other packages this plan would update or put in again: their own steps come first. New ones it needs are
     * installed with it. Pure.
     */
    public static List<String> others(JSONObject plan, String jdk) {
        List<String> out = new ArrayList<>();
        JSONArray changes = plan == null ? null : plan.optJSONArray("changes");
        for (int i = 0; changes != null && i < changes.length(); i++) {
            JSONObject c = changes.optJSONObject(i);
            if (c != null && !"install".equals(c.optString("type")) && !jdk.equals(c.optString("name"))) out.add(c.optString("name"));
        }
        return out;
    }

    /**
     * The download, on a copy of pkg's database where the packages are not locked: nothing is unlocked on the real one
     * while the panel runs. $1 pkg's database, $2 the package, then the packages to unlock there. A copy that a download
     * killed halfway left goes first (six hours old: no download lasts that long).
     */
    public static final String FETCH = "find /var/tmp -maxdepth 1 -type d -user root -name 'daemoxcp-web-java.??????' -mmin +360 -exec rm -rf {} + 2>/dev/null; "
            + "t=$(mktemp -d /var/tmp/daemoxcp-web-java.XXXXXX) || exit 1; trap 'rm -rf \"$t\"' EXIT; trap 'exit 1' HUP INT TERM; "
            + "cp -Rp \"$1\"/. \"$t\"/ || exit 1; touch \"$t\"; p=$2; shift 2; "
            + "for n in \"$@\"; do pkg -o PKG_DBDIR=\"$t\" unlock -qy \"$n\" >/dev/null 2>&1; done; "
            + "pkg -o PKG_DBDIR=\"$t\" upgrade -F -y -U \"$p\" 2>&1";

    /** The values of {@link #FETCH}. */
    public static List<String> fetchValues(String jdk, JSONObject plan) {
        List<String> v = new ArrayList<>(List.of(PackagePlan.dbFolder(), jdk));
        v.addAll(unlocked(plan));
        return v;
    }

    private static List<String> unlocked(JSONObject plan) {
        List<String> out = new ArrayList<>();
        JSONArray a = plan.optJSONArray("unlockedPackages");
        for (int i = 0; a != null && i < a.length(); i++) out.add(a.optString(i));
        return out;
    }

    // ===================== the hand-over =====================

    /**
     * What the program must do and nothing else, one key a line: the package, its folder, the versions, the panel's jar,
     * the log, what to unlock, and every change pkg may make. Pure.
     */
    static String planText(String jdk, String home, String jar, String log, JSONObject plan) throws IOException {
        String from = "", to = "";
        List<String> lines = new ArrayList<>();
        JSONArray changes = plan.optJSONArray("changes");
        for (int i = 0; changes != null && i < changes.length(); i++) {
            JSONObject c = changes.getJSONObject(i);
            String type = c.optString("type"), name = c.optString("name"), a = c.optString("from"), b = c.optString("to");
            if (jdk.equals(name)) {
                if (!"upgrade".equals(type)) throw new IOException("the plan does not update " + jdk + " (" + type + ")");
                from = a;
                to = b;
                lines.add("change=upgrade " + word(name) + " " + word(a) + " " + word(b));
            } else if ("install".equals(type)) {
                lines.add("change=install " + word(name) + " " + word(b));
            } else throw new IOException("the plan changes " + name + " too (" + type + ")");
        }
        if (from.isEmpty()) throw new IOException("the plan does not update " + jdk);
        StringBuilder s = new StringBuilder("package=" + word(jdk) + "\nhome=" + path(home) + "\nfrom=" + from + "\nto=" + to
                + "\njar=" + path(jar) + "\nlog=" + (log.isEmpty() ? "" : path(log)) + "\n");
        for (String n : unlocked(plan)) s.append("unlock=").append(word(n)).append('\n');
        for (String l : lines) s.append(l).append('\n');
        return s.toString();
    }

    private static String word(String s) throws IOException {
        if (!WORD.matcher(s).matches()) throw new IOException("not a name or a version: " + s);
        return s;
    }

    private static String path(String s) throws IOException {
        if (!PATH.matcher(s).matches() || s.contains("..")) throw new IOException("not a path: " + s);
        return s;
    }

    /**
     * Gives the approved plan to the program, which waits for this job's end and then stops the panel. The state says
     * "running" from here on: no other job starts in between (PackageQueue.take, Access.guard, RestartLock.ahead).
     *
     * @return null once handed over; otherwise the job of the panel's that is still running, and nothing has begun
     */
    public static synchronized String handOver(String jdk, JSONObject plan) throws IOException, InterruptedException {
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) Files.createDirectories(dir);
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
        // First the door closed to new jobs, then the look at those running: the other way round one could slip in.
        writeState(jdk, plan, null);
        try {
            String mine = runningWork(), busy = RunningWork.besidesThePackages(mine == null ? "" : mine);
            if (busy != null) {
                Files.deleteIfExists(statusFile());
                return busy;
            }
            long now = System.currentTimeMillis();
            Path log = JobJournal.open("java-" + now, JOB_TYPE, now);
            String text = planText(jdk, home().toString(), RcService.jarPath(), log == null ? "" : log.toString(), plan);
            AtomicReplace.text(dir.resolve("plan"), text, "rw-------");
            writeState(jdk, plan, log);
            launch("update", log);
        } catch (IOException | InterruptedException | RuntimeException e) {
            Files.deleteIfExists(statusFile());
            throw e;
        }
        finishAsked = false;
        LOGGER.info("[JavaUpdate] " + PackagePlan.changesInLines(plan) + " handed to " + script + ", detached");
        return null;
    }

    private static void writeState(String jdk, JSONObject plan, Path log) throws IOException {
        String from = "";
        JSONArray changes = plan.getJSONArray("changes");
        for (int i = 0; i < changes.length(); i++)
            if (jdk.equals(changes.getJSONObject(i).optString("name"))) from = changes.getJSONObject(i).optString("from");
        String at = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString();
        AtomicReplace.text(statusFile(), "state=running\nstep=turn\nreason=\ndetail=\npackage=" + jdk + "\nfrom=" + from + "\nto="
                + PackagePlan.plannedVersion(plan, jdk) + "\npid=\nstarted=" + at + "\nupdated=" + at + "\nlog="
                + (log == null ? "" : log) + "\n", "rw-------");
    }

    /** daemon(8), sh and the program with its one word: a session of its own, its output in the log. */
    static void launch(String command, Path log) throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>(List.of(daemon, "-f"));
        if (log != null) cmd.addAll(List.of("-o", log.toString()));
        cmd.addAll(List.of("-t", "daemoxcp-web-java", "/bin/sh", script.toString(), command));
        ProcessBuilder pb = new ProcessBuilder(cmd);
        Shell.applyPath(pb);
        pb.environment().remove("PWD");
        pb.directory(new File("/"));
        pb.redirectInput(ProcessBuilder.Redirect.from(new File("/dev/null")));
        pb.redirectErrorStream(true);
        pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        Process p = Shell.start(pb);
        if (!p.waitFor(20, TimeUnit.SECONDS)) {
            ProcessStop.force(p);
            throw new IOException(daemon + " did not answer");
        }
        if (p.exitValue() != 0) throw new IOException(daemon + " exited " + p.exitValue());
    }
}
