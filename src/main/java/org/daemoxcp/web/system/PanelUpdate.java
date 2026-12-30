package org.daemoxcp.web.system;

import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The panel's update with one click, from the Updates page (ONE-CLICK-UPDATE.md, stage 2), and the program that does it.
 *
 * <p>The program is {@value #RESOURCE}, a sh script this jar carries: at every start the root part installs it as
 * {@code /usr/local/sbin/daemoxcp-web-update} (root:wheel, 0755), with a rename, so that an update already running
 * keeps reading the copy it opened. From the server's terminal it is the same program.
 *
 * <p>The button, in three moves. Root never downloads (ROOT-REDUCTION.md, 7a): it asks the work part
 * ({@link ReleaseDownload}) for the four files of the release into the hand-off folder,
 * {@code /var/db/daemoxcp-web/update-files}. Then it starts the program detached with daemon(8) (new session, no
 * terminal, the output in /var/log/daemoxcp-web/panel-update-STAMP.log, outside the boot environment):
 * {@code daemoxcp-web-update upgrade --source <hand-off folder> --version V}. The program copies the files into a folder
 * of root's alone, checks the signature with the key written inside it, stops the panel and starts it again; where it
 * is goes into {@value #STATUS_NAME}, which the panel reads, also after its own restart. The download's step is the
 * panel's: it writes the same file, without a pid, until the program writes its own.
 *
 * <p>Only the version that {@link ReleaseCheck} found newer is installed: the request names it, and it must be that one.
 * The page offers the button only when nothing would be cut half way: no job of the panel running (RunningWork), no
 * server restart scheduled, no version jump half done, the work part answering, its hand-off folder in order.
 *
 * <p>For a test server only: {@link #testRelease()}.
 */
public final class PanelUpdate {

    private static final Logger LOGGER = Logger.getLogger(PanelUpdate.class.getName());

    private PanelUpdate() {}

    /** The script inside the jar. */
    static final String RESOURCE = "/upgrade/daemoxcp-web-update.sh";

    /** Where it is installed: root's, in the system's PATH for the terminal. The tests move it. */
    static Path script = Path.of("/usr/local/sbin/daemoxcp-web-update");

    /** The folder of its state and its logs, outside the boot environment. The tests move it. */
    static Path stateDir = Path.of("/var/log/daemoxcp-web");

    static final String STATUS_NAME = "panel-update.status";

    /** The script's lock (lockf): one upgrade or rollback at a time. The tests move it. */
    static Path lock = Path.of("/var/run/daemoxcp-web-update.lock");

    /** The hand-off folder the program is given (--source). The tests move it. */
    static Path source = ReleaseDownload.folder();

    /**
     * How long a state written by the panel counts as running without the program's pid, when no download of this
     * process is under way: the program writes its own state within a second of its start; if it has not after
     * this, it did not start. It also covers a panel restarted during a download, which then shows as interrupted.
     */
    static final Duration STARTING = Duration.ofSeconds(60);

    /** daemon(8) of the base system. */
    static String daemon = "/usr/sbin/daemon";

    /** How many logs of past updates are kept. */
    static final int KEEP = 10;

    /** The work part's download: its own limit (ReleaseDownload.LIMIT) and two minutes more for the answer. */
    static final long DOWNLOAD_SECONDS = ReleaseDownload.LIMIT.toSeconds() + 120;

    /** A version as the program accepts it: three numbers and an optional pre-release suffix. */
    public static final Pattern VERSION = Pattern.compile("[0-9]{1,5}\\.[0-9]{1,5}\\.[0-9]{1,5}(-[0-9A-Za-z]{1,18}(\\.[0-9A-Za-z]{1,18}){0,4})?");

    /** The keys the program writes, in its order; nothing else is read. */
    static final List<String> KEYS = List.of("state", "step", "command", "version", "from", "work", "boot_environment",
            "pid", "updated", "message");

    /**
     * The program's keys as the Updates page reads them, written out: a name changed on one side only is then a name the
     * browser test's data no longer finds in the server's code (MockKeysTest). The pid stays here.
     */
    static final Map<String, String> PAGE_NAMES = Map.of("state", "state", "step", "step", "command", "command",
            "version", "version", "from", "from", "work", "work", "boot_environment", "bootEnvironment",
            "updated", "updated", "message", "message");

    /** The message of a download that failed, as {@link #downloadFailed} writes it: the reason and the file. */
    static final Pattern DOWNLOAD_FAILED = Pattern.compile("download failed: (" + ReleaseDownload.ERROR.pattern()
            + "|work_part)(?: ([a-z.-]{1,40}))?");

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd-HHmmss").withZone(ZoneOffset.UTC);

    /** The version being downloaded by this process, or null: the download has no pid of its own. */
    private static volatile String downloading;

    private static boolean watched;

    // ===================== the program on the disk =====================

    /** The script this jar carries. */
    static byte[] carried() throws IOException {
        try (InputStream in = PanelUpdate.class.getResourceAsStream(RESOURCE)) {
            if (in == null) throw new IOException(RESOURCE + " is not in the jar");
            return in.readAllBytes();
        }
    }

    /**
     * At the root part's start (RootPartStart.bootRepairs): the program installed, or rewritten when it is not this
     * jar's or its rights are not root's 0755; and the update named among the jobs a server restart waits for
     * (RunningWork). Nothing is said when the program is already right: the second start of an update must be silent.
     * Only as root, on a system with /usr/local/sbin.
     */
    public static synchronized void ensureAtBoot() {
        if (!root()) return;
        if (!watched) {
            watched = true;
            RunningWork.watch(PanelUpdate::runningWork);
        }
        settleInterrupted(PanelInfo.build().version());
        try {
            if (!Files.isDirectory(script.getParent())) return;
            if (install(script, carried()))
                LOGGER.info("[PanelUpdate] DONE: " + script + " is this panel's update program (version "
                        + PanelInfo.build().version() + "): the Updates page installs a new release with it");
        } catch (IOException | RuntimeException e) {
            LOGGER.warning("[PanelUpdate] Cannot install " + script + ": " + e.getMessage());
        }
    }

    /**
     * An update of the panel cut in the middle (the power, a killed process: its "running" is on the disk and its process
     * is gone) says at the panel's next start how it ended, because by then it has: the new jar comes in one rename, so
     * the version that starts is either the new one, and its start has just made the migrations, or the one from before,
     * and nothing was changed. The folder and the boot environment to go back with stay named. A way back cut in the
     * middle is left as it is, for a person to look at.
     */
    static void settleInterrupted(String current) {
        Path file = stateDir.resolve(STATUS_NAME);
        Map<String, String> st = readStatus(file);
        // The copies of an update that was cut and begun again at once, before the panel said how the first had ended. An
        // hour old: not those of somebody who checks a release at the terminal now.
        if (!running(st, Instant.now())) removeCopies(Duration.ofHours(1));
        String pid = st.getOrDefault("pid", ""), step = st.getOrDefault("step", "");
        if (!"running".equals(st.get("state")) || !"upgrade".equals(st.get("command")) || "rollback".equals(step)
                || pid.isEmpty() || alive(pid)) return;
        boolean arrived = current.equals(st.get("version")), before = current.equals(st.get("from"));
        if (arrived == before) return;
        st.put("state", arrived ? "done" : "failed");
        if (arrived) st.put("step", "done");
        st.put("pid", "");
        st.put("updated", String.valueOf(Instant.now().truncatedTo(ChronoUnit.SECONDS)));
        st.put("message", printable("interrupted at " + step + (arrived ? "; " + current + " started by itself and runs"
                : "; nothing was changed, " + current + " runs")));
        StringBuilder text = new StringBuilder();
        for (String k : KEYS) text.append(k).append('=').append(st.getOrDefault(k, "")).append('\n');
        removeCopies(Duration.ZERO);
        try {
            AtomicReplace.text(file, text.toString(), "rw-------");
            LOGGER.info("[PanelUpdate] DONE: the update to " + st.get("version") + ", " + st.get("message"));
        } catch (IOException e) {
            LOGGER.warning("[PanelUpdate] The interrupted update's state not written: " + e.getMessage());
        }
    }

    /** Where the program copies the release it installs. A variable only for the tests. */
    static Path temporary = Path.of("/var/tmp");
    private static final Pattern COPY = Pattern.compile("daemoxcp-web-update\\.[A-Za-z0-9]{6}");

    /**
     * The release's copy that the interrupted program had no time to remove, 30 MB each time (23/12/2026): only a folder
     * with that program's name, of this user, {@code older} than this start, and only the files in it. Anything else in it
     * stays, and the folder with it.
     */
    private static void removeCopies(Duration older) {
        // Asked of a new handle: the clock is set right at a boot, FreeBSD then moves every process's start with it, and the
        // JVM's own handle, which remembers the one from before, answers nothing any more (measured on 23/12/2026).
        Instant start = ProcessHandle.of(ProcessHandle.current().pid()).flatMap(h -> h.info().startInstant()).orElse(Instant.EPOCH).minus(older);
        try (java.nio.file.DirectoryStream<Path> all = Files.newDirectoryStream(temporary, f -> COPY.matcher(f.getFileName().toString()).matches())) {
            for (Path folder : all) {
                try {
                    PosixFileAttributes a = Files.readAttributes(folder, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    if (!a.isDirectory() || !a.owner().getName().equals(System.getProperty("user.name")) || !a.lastModifiedTime().toInstant().isBefore(start)) continue;
                    try (java.nio.file.DirectoryStream<Path> files = Files.newDirectoryStream(folder)) {
                        for (Path f : files) if (Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) Files.delete(f);
                    }
                    Files.delete(folder);
                } catch (IOException | java.nio.file.DirectoryIteratorException e) {
                    // One that stays does not keep the others: the order a folder is read in is the disk's, not ours.
                    LOGGER.warning("[PanelUpdate] The interrupted update's copy of the release not removed: " + e.getMessage());
                }
            }
        } catch (IOException | java.nio.file.DirectoryIteratorException e) {
            LOGGER.warning("[PanelUpdate] The interrupted updates' copies of the release not looked for: " + e.getMessage());
        }
    }

    /**
     * Writes {@code content} at {@code target} with a rename (AtomicReplace: a new file, so whoever has the old one open
     * keeps reading it; a link in its place replaced, never followed), of the writer (root) and of wheel, 0755. False
     * if it was already so.
     */
    static boolean install(Path target, byte[] content) throws IOException {
        if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) && Arrays.equals(Files.readAllBytes(target), content)
                && rightsOk(target)) return false;
        AtomicReplace.text(target, new String(content, StandardCharsets.UTF_8), "rwxr-xr-x", "wheel");
        return true;
    }

    /** rwxr-xr-x, and root's when the panel is root: nobody else may change what root will run. */
    static boolean rightsOk(Path p) throws IOException {
        PosixFileAttributes a = Files.readAttributes(p, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!PosixFilePermissions.toString(a.permissions()).equals("rwxr-xr-x")) return false;
        return !root() || ("root".equals(a.owner().getName()) && "wheel".equals(a.group().getName()));
    }

    private static boolean root() {
        return "root".equals(System.getProperty("user.name"));
    }

    // ===================== where it is =====================

    /** The last state written, key by key, only the known keys with printable values; empty if none. */
    static Map<String, String> readStatus(Path file) {
        Map<String, String> m = new LinkedHashMap<>();
        try {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 16 * 1024) return m;
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                int eq = line.indexOf('=');
                if (eq <= 0) continue;
                String k = line.substring(0, eq), v = line.substring(eq + 1);
                if (KEYS.contains(k) && v.matches("[\\x20-\\x7E]{0,1000}")) m.putIfAbsent(k, v);
            }
        } catch (IOException | java.io.UncheckedIOException e) {
            return new LinkedHashMap<>();
        }
        return m;
    }

    /**
     * Running: the program wrote "running" and its process is still there; or the state is the panel's own (no pid)
     * and this process is downloading the release, or has just started the program, which has not written its own
     * state yet (written less than {@link #STARTING} ago).
     */
    static boolean running(Map<String, String> st, Instant now) {
        if (!"running".equals(st.get("state"))) return false;
        String pid = st.getOrDefault("pid", "");
        if (!pid.isEmpty()) return alive(pid);
        if (downloading != null) return true;
        try {
            Instant at = Instant.parse(st.getOrDefault("updated", ""));
            return !at.isAfter(now.plusSeconds(5)) && at.plus(STARTING).isAfter(now);
        } catch (java.time.format.DateTimeParseException e) {
            return false;
        }
    }

    /** Whether the update program is at work now: this start may be one of its own. */
    static boolean underWay() {
        return running(readStatus(stateDir.resolve(STATUS_NAME)), Instant.now());
    }

    /** The process that wrote "running" is still there, and it is the update program. */
    static boolean alive(String pid) {
        if (pid == null || !pid.matches("[0-9]{1,10}")) return false;
        return ProcessHandle.of(Long.parseLong(pid)).filter(ProcessHandle::isAlive)
                .map(h -> h.info().commandLine().map(c -> c.contains("daemoxcp-web-update")).orElse(true))
                .orElse(false);
    }

    /** For RunningWork: the update while it runs, so that a server restart waits for it. */
    private static String runningWork() {
        String v = downloading;
        if (v != null) return RunningWork.described("Panel update to " + v, "download");
        Map<String, String> st = readStatus(stateDir.resolve(STATUS_NAME));
        return running(st, Instant.now()) ? RunningWork.described("Panel update to " + st.getOrDefault("version", "?"),
                st.getOrDefault("step", "")) : null;
    }

    /**
     * For the Updates page: whether the program is there, whether an update is running, the last one (running,
     * done, failed, rolled_back, rollback_failed, or interrupted when its process is gone), and whether the button can
     * be pressed now (canInstall), or why not (notNow, a code the page translates, with a detail for some).
     */
    public static JSONObject status() {
        JSONObject r = new JSONObject().put("success", true).put("installed", Files.isExecutable(script));
        Map<String, String> st = readStatus(stateDir.resolve(STATUS_NAME));
        boolean running = false;
        if (!st.isEmpty()) {
            JSONObject last = new JSONObject();
            st.forEach((k, v) -> { String name = PAGE_NAMES.get(k); if (name != null) last.put(name, v); });
            if ("running".equals(st.get("state"))) {
                if (running(st, Instant.now())) running = true;
                else last.put("state", "interrupted");
            }
            if ("failed".equals(last.optString("state")) && "download".equals(last.optString("step"))) {
                Matcher m = DOWNLOAD_FAILED.matcher(last.optString("message"));
                if (m.matches()) last.put("downloadError", m.group(1)).put("downloadFile", m.group(2) == null ? "" : m.group(2));
            }
            r.put("last", last);
        }
        r.put("running", running);
        JSONObject why = notNow(running, ReleaseCheck.available());
        r.put("canInstall", why == null);
        if (why != null) {
            r.put("notNow", why.getString("code"));
            if (why.has("detail")) r.put("notNowDetail", why.getString("detail"));
        }
        return r;
    }

    /** What the panel itself must let happen before an update: the parts the tests replace. */
    record Conditions(boolean restartScheduled, boolean jumpHalfWay, String workPart, String handoff, String busy) {}

    /** The conditions now. */
    static java.util.function.Supplier<Conditions> conditions = () -> {
        RestartLock.State restart = RestartLock.current();
        return new Conditions(restart.scheduled() || !restart.known(), VersionJump.halfWay(), WorkPart.notAvailableReason(),
                WorkPart.handoffProblem(), RunningWork.first());
    };

    /**
     * Why the button cannot be pressed now ({@code code}, and for some a {@code detail} in English), or null. In the
     * order a person can do something about it; the conditions asked only when the first ones pass.
     */
    static JSONObject notNow(boolean running, JSONObject newest) {
        if (running) return why("running", null);
        if (newest == null) return why("nothing_newer", null);
        if (!Files.isExecutable(script)) return why("not_installed", null);
        if (!new File(daemon).canExecute()) return why("no_daemon", null);
        Conditions c = conditions.get();
        if (c.restartScheduled()) return why("restart", null);
        if (c.jumpHalfWay()) return why("jump", null);
        if (c.workPart() != null) return why("work_part", c.workPart());
        if (c.handoff() != null) return why("handoff", c.handoff());
        if (c.busy() != null) return why("busy", c.busy());
        return null;
    }

    private static JSONObject why(String code, String detail) {
        JSONObject j = new JSONObject().put("code", code);
        if (detail != null) j.put("detail", detail.length() > 300 ? detail.substring(0, 300) : detail);
        return j;
    }

    // ===================== the button =====================

    /**
     * "Install": the release {@code version}, which must be the one {@link ReleaseCheck} found newer. The answer comes
     * at once: the download and the program's start go on in a thread of their own, and the page follows
     * {@link #status()}.
     */
    public static JSONObject start(String version) {
        return start(version, ReleaseCheck.available());
    }

    /** {@link #start(String)} with the release the check found newer ({@code newest}, null if none). */
    static synchronized JSONObject start(String version, JSONObject newest) {
        JSONObject no = new JSONObject().put("success", false);
        if (version == null || !VERSION.matcher(version).matches()) return no.put("error", "bad_version");
        if (newest == null || !version.equals(newest.optString("version"))) return no.put("error", "not_newest");
        Map<String, String> st = readStatus(stateDir.resolve(STATUS_NAME));
        JSONObject why = notNow(running(st, Instant.now()), newest);
        if (why != null) return no.put("error", why.getString("code")).put("detail", why.optString("detail", ""));
        String from = newest.optString("current", "");
        try {
            writeState("running", "download", version, from, "downloading the release");
        } catch (IOException e) {
            LOGGER.warning("[PanelUpdate] Cannot start the update to " + version + ": " + e.getMessage());
            return no.put("error", "cannot_start");
        }
        downloading = version;
        Thread t = new Thread(() -> downloadAndLaunch(version, from), "panel-update");
        t.setDaemon(true);
        t.start();
        LOGGER.info("[PanelUpdate] Update to " + version + " started: the work part downloads the release");
        return new JSONObject().put("success", true).put("version", version);
    }

    /** How the work part is asked for the release. The tests put their own in its place. */
    static java.util.function.Function<String, JSONObject> download = version -> {
        try {
            return WorkPart.call(ReleaseDownload.CALL, new JSONObject().put("version", version), DOWNLOAD_SECONDS);
        } catch (IOException e) {
            LOGGER.warning("[PanelUpdate] The work part did not download the release " + version + ": " + e.getMessage());
            return new JSONObject().put("ok", false).put("error", "work_part");
        }
    };

    /** The download, then the program: what the button set going, to its end or its failure, written in the state. */
    static void downloadAndLaunch(String version, String from) {
        try {
            JSONObject got = download.apply(version);
            if (!got.optBoolean("ok", false)) {
                downloadFailed(version, from, got);
                return;
            }
            // Written again now: the program has STARTING from here to write its own state.
            writeState("running", "files", version, from, "release downloaded, the update program starts");
            Path log = launch(version);
            LOGGER.info("[PanelUpdate] Update to " + version + " handed to " + script + " (detached), log " + log);
        } catch (IOException e) {
            LOGGER.warning("[PanelUpdate] Cannot start the update program for " + version + ": " + e.getMessage());
            writeQuietly("failed", "files", version, from, "the update program could not be started: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            writeQuietly("failed", "files", version, from, "the update program could not be started: interrupted");
        } finally {
            downloading = null;
        }
    }

    /** A download that did not end with the four files: the reason (a closed list) and the file, in the state. */
    private static void downloadFailed(String version, String from, JSONObject got) {
        String error = got.optString("error", "");
        if (!error.equals("work_part") && !ReleaseDownload.ERROR.matcher(error).matches()) error = "network";
        String file = got.optString("file", "");
        if (!ReleaseDownload.names().contains(file)) file = "";
        LOGGER.warning("[PanelUpdate] The release " + version + " was not downloaded: " + error + (file.isEmpty() ? "" : " (" + file + ")")
                + "; nothing was installed");
        writeQuietly("failed", "download", version, from, "download failed: " + error + (file.isEmpty() ? "" : " " + file));
    }

    private static void writeQuietly(String state, String step, String version, String from, String message) {
        try {
            writeState(state, step, version, from, message);
        } catch (IOException e) {
            LOGGER.warning("[PanelUpdate] The update's state not written (" + state + ", " + message + "): " + e.getMessage());
        }
    }

    /**
     * The state the page reads while the step is the panel's (the download, the program's start), in the program's
     * format and file, without a pid. Without it the page, asking a moment after the button, would read the last
     * update's outcome and offer the button again.
     */
    static void writeState(String state, String step, String version, String from, String message) throws IOException {
        Files.createDirectories(stateDir);
        Files.setPosixFilePermissions(stateDir, PosixFilePermissions.fromString("rwx------"));
        String text = "state=" + state + "\nstep=" + step + "\ncommand=upgrade\nversion=" + version + "\nfrom="
                + (VERSION.matcher(from).matches() ? from : "") + "\nwork=\nboot_environment=\npid=\nupdated="
                + Instant.now().truncatedTo(ChronoUnit.SECONDS) + "\nmessage=" + printable(message) + "\n";
        AtomicReplace.text(stateDir.resolve(STATUS_NAME), text, "rw-------");
    }

    /** One line of printable ASCII, at most 300 characters: what readStatus accepts back. Pure. */
    static String printable(String s) {
        String p = (s == null ? "" : s).replaceAll("[^\\x20-\\x7E]", " ");
        return p.length() > 300 ? p.substring(0, 300) : p;
    }

    /** A test server's release: where the work part downloads it, and the key the program trusts it with. */
    record TestRelease(String releases, String trustKey) {}

    /**
     * For a test server only: the releases taken from another address and trusted with a test key, given to the
     * panel's Java by root (rc.conf: daemoxcp_web_opts="-Ddaemoxcp.web.update.releases=URL
     * -Ddaemoxcp.web.update.trustKey=FILE"; the work part's command line carries them too). Both, or nothing: a real
     * server downloads from GitHub and trusts only the key written in the program.
     */
    static TestRelease testRelease() {
        String releases = System.getProperty("daemoxcp.web.update.releases", "");
        String key = System.getProperty("daemoxcp.web.update.trustKey", "");
        if (releases.isBlank() || key.isBlank()) return null;
        return new TestRelease(releases, key);
    }

    /** daemon(8), the program and its words: "upgrade --source DIR --version V". Returns its log. */
    static Path launch(String version) throws IOException, InterruptedException {
        Files.createDirectories(stateDir);
        Files.setPosixFilePermissions(stateDir, PosixFilePermissions.fromString("rwx------"));
        prune();
        Path log = stateDir.resolve("panel-update-" + STAMP.format(Instant.now()) + ".log");
        if (Files.exists(log, LinkOption.NOFOLLOW_LINKS)) throw new IOException("an update started in this same second: " + log);
        Files.createFile(log, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        List<String> cmd = new ArrayList<>(List.of(daemon, "-f", "-o", log.toString(), "-t", "daemoxcp-web-update",
                "/bin/sh", script.toString(), "upgrade", "--source", source.toString(), "--version", version));
        TestRelease test = testRelease();
        if (test != null) {
            cmd.addAll(List.of("--trust-key", test.trustKey()));
            LOGGER.info("[PanelUpdate] Test release: from " + test.releases() + ", trusted with " + test.trustKey());
        }
        ProcessBuilder pb = new ProcessBuilder(cmd);
        org.daemoxcp.web.util.Shell.applyPath(pb);
        // Started from /: no PWD of the panel's folder for the program (Shell.start would carry it).
        pb.environment().remove("PWD");
        pb.environment().put("DAEMOXCP_WEB_UPDATE_STATE", stateDir.toString());
        pb.environment().put("DAEMOXCP_WEB_UPDATE_LOCK", lock.toString());
        pb.directory(new File("/"));
        pb.redirectInput(ProcessBuilder.Redirect.from(new File("/dev/null")));
        pb.redirectErrorStream(true);
        pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        Process p = org.daemoxcp.web.util.Shell.start(pb);
        if (!p.waitFor(20, TimeUnit.SECONDS)) {
            org.daemoxcp.web.util.ProcessStop.force(p);
            throw new IOException(daemon + " did not answer");
        }
        if (p.exitValue() != 0) throw new IOException(daemon + " exited " + p.exitValue());
        return log;
    }

    /** The logs of past updates beyond the newest {@link #KEEP}. */
    static void prune() {
        try (var files = Files.list(stateDir)) {
            List<Path> logs = files.filter(f -> f.getFileName().toString().matches("panel-update-[0-9-]+\\.log")).sorted().toList();
            for (int i = 0; i < logs.size() - KEEP; i++) Files.deleteIfExists(logs.get(i));
        } catch (IOException e) {
            LOGGER.fine("[PanelUpdate] old logs not pruned: " + e.getMessage());
        }
    }
}
