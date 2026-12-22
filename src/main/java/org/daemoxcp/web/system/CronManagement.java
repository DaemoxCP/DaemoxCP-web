package org.daemoxcp.web.system;

import org.json.JSONArray;
import org.json.JSONObject;
import org.daemoxcp.web.i18n.I18n;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * The Cron page: the users' crontabs, to read, create, edit, disable, delete
 * and run right away; the system ones to read.
 *
 * How it works, always:
 *  - every change carries the version of the crontab that the page read (a digest of the
 *    text): if it changed in the meantime (another tab, "crontab -e" on the server) the
 *    answer is 409 and nothing is touched;
 *  - the new text is checked here with the rules of cron (Cron), then crontab installs it,
 *    which checks it again and rejects it whole if something is wrong: a crontab is never
 *    left half done;
 *  - before installing, the previous version goes into a copy (the last 20 per user), from
 *    which one can go back;
 *  - the lines the panel does not touch are rewritten identical, byte for byte.
 *
 * What comes from the page goes through a whitelist: existing users with simple names,
 * printable ASCII characters, maximum lengths. The commands do not end up in the panel's log:
 * they can contain passwords (a mysqldump, a curl with a token).
 *
 * "Run now" runs the command as cron would: as the crontab's user (their groups, their home
 * directory), with the variables written above the job, /bin/sh unless SHELL is set. It does
 * not apply the limits of the login class. It runs in a separate job, with a time limit, and
 * the page follows its output.
 *
 * <p>Since CLASS-SPLIT.md stage 4f this class keeps the crontabs listed and read, the users and the read-only ones,
 * the system as the page sees it ({@link OsAccess}) and the runs under way, which the restart waits for. The rest is
 * in {@link CronEdits} (a job saved, switched, deleted, the variables, the whole text), {@link CronMoves} (jobs moved
 * to their site's user), {@link CronVersions} (the copies, and the version a text is), {@link CronHistory} (what cron
 * ran) and {@link CronRuns} ("run now"). Every operation on the crontabs, wherever it lives, holds this class's
 * monitor ({@code synchronized (CronManagement.class)}): one at a time over all of them, as before the split.
 */
public final class CronManagement {

    static final Logger LOGGER = Logger.getLogger(CronManagement.class.getName());

    private CronManagement() {}

    /** A response: the HTTP code and the JSON body. */
    public record Reply(int status, JSONObject body) {}

    static final int MAX_TEXT = 64 * 1024;
    /**
     * The most of a crontab the panel reads: what it writes at most, and crontab(1)'s three-line header. A site's user,
     * or a jail's root, may install a larger one with crontab(1) (it has no limit of its own); read whole and parsed
     * line by line under the page's lock it kept every other cron action waiting (security review of 01/12/2026, F69).
     * Past it the crontab is shown as too large, never parsed.
     */
    static final int READ_CEILING = MAX_TEXT + 1024;
    static final int MAX_OUTPUT = 256 * 1024;

    /** Simple user names: they end up in a path and in a command line. */
    static final Pattern USER_PATTERN = Pattern.compile("[A-Za-z_][A-Za-z0-9_.-]{0,31}");
    static final Pattern HEX = Pattern.compile("[0-9a-f]{64}");
    static final DateTimeFormatter ISO = DateTimeFormatter.ISO_OFFSET_DATE_TIME;

    // ===================== What lies outside =====================

    /** A user from /etc/passwd. */
    record User(String name, int uid, int gid, String home) {}

    /** The system: crontab, users, logs, processes. Separate so that the tests can replace it. */
    interface OsAccess {
        /** The user's crontab without the crontab header, or null if they have none. */
        String read(String user) throws IOException;
        /** Installs the text with crontab, which rejects it whole if invalid: IOException with its message. */
        void install(String user, String text) throws IOException;
        void remove(String user) throws IOException;
        List<String> usersWithCrontab() throws IOException;
        List<User> users() throws IOException;
        /** The user's groups (id -G), numeric. */
        List<String> groups(String user) throws IOException;
        /** The tail of /var/log/cron. */
        String log() throws IOException;
        /** /etc/crontab and the files of cron.d: path -> text. */
        Map<String, String> isSystem() throws IOException;
        Process start(List<String> command, Map<String, String> environment, Path folder) throws IOException;
    }

    /**
     * The crontabs as the page sees them: a site's user's where its site's PHP runs, in its jail (JailCron, PHP-JAILS.md
     * stage 5), anyone else's on the server.
     */
    static OsAccess os = new RealOs(true);
    /** The server's own crontabs only, whoever's they are: what JailCron moves from and to the server. */
    static OsAccess hostOs = new RealOs(false);
    static Path versionsFolder = Path.of("/home/panel/configurations_files/cron_backup");
    static LongSupplier clock = System::currentTimeMillis;
    static Supplier<ZoneId> zone = ZoneId::systemDefault;

    // ===================== Helpers =====================

    /** A refusal in the pages' shape: {success: false, error}, the sentence in the panel's language. */
    static Reply error(int status, String message) {
        return new Reply(status, new JSONObject().put("success", false).put("error", message));
    }

    /** What failed said by its kind: never the exception's text, which may hold a path or crontab(1)'s words (r19). */
    static String kind(Exception e) { return e.getClass().getSimpleName(); }

    static Reply ok(JSONObject o) { return new Reply(200, o.put("success", true)); }

    static ZonedDateTime now() {
        return ZonedDateTime.ofInstant(Instant.ofEpochMilli(clock.getAsLong()), zone.get());
    }

    /** Printable ASCII only: the whitelist for the fields that come from the page. */
    static boolean printable(String s) {
        for (int k = 0; k < s.length(); k++) if (s.charAt(k) < 0x20 || s.charAt(k) > 0x7E) return false;
        return true;
    }

    /** The user, if the name is simple and exists in /etc/passwd; otherwise null. */
    static User user(String name) throws IOException {
        if (name == null || !USER_PATTERN.matcher(name).matches()) return null;
        for (User u : os.users()) if (u.name().equals(name)) return u;
        return null;
    }

    /** The users it makes sense to offer for a new crontab: root, www and the people. */
    private static boolean offerable(User u) {
        return u.uid() == 0 || "www".equals(u.name()) || (u.uid() >= 1000 && u.uid() < 65534);
    }

    // ===================== Reading =====================

    /**
     * Root's crontab is read-only in the panel (decision 3a of PRIVILEGE-SEPARATION.md, stage 4, 27/11/2026): every line of
     * it, every variable (SHELL, PATH) and "run now" is a command run as root, for whoever holds the web part. It is
     * shown, its history and versions too; a site's job can still be moved out of it to its site's user (move), which
     * takes a line away from root and never adds one. The crontabs of the sites, of www and of people stay editable.
     * Every other account with uid 0 is root too, whatever its name: FreeBSD ships {@code toor}, and cron runs its lines
     * as uid 0 (seen offered on the VM's cron page, 27/11/2026). The web part's own user is read-only as well: its lines
     * would run as the user that holds the sign-in's database, so a role that may change cron jobs but not administrators
     * could make itself one. It is not a site, www or a person.
     */
    public static final Set<String> READ_ONLY = Set.of("root", PanelSeparation.USER);

    /** A crontab whose lines run as root: root's, or that of an account with uid 0. When /etc/passwd cannot be read, yes. */
    static boolean readOnlyUser(String name) {
        if (name == null) return false;
        if (READ_ONLY.contains(name)) return true;
        try {
            User u = user(name);
            return u != null && u.uid() == 0;
        } catch (IOException e) {
            return true;
        }
    }

    /**
     * Why a crontab is read-only, for the page's sentence: "root" when its lines run as uid 0, "panel" when they run as
     * the web part's user; null when it is not.
     */
    static String readOnlyKind(String name, int uid) {
        if (uid == 0 || "root".equals(name)) return "root";
        return READ_ONLY.contains(name) ? "panel" : null;
    }

    /** The refusal for a crontab that runs as root ({@link #readOnlyUser}), or null. */
    static Reply readOnly(String name) {
        if (!readOnlyUser(name)) return null;
        LOGGER.warning("A change to " + name + "'s crontab refused: it is read-only in the panel");
        return error(403, I18n.tr("server.cronJobs.readOnly", Map.of("user", name)));
    }

    /** Everything the page needs: users, crontabs with their lines, system cron. */
    public static Reply listOf() {
        synchronized (CronManagement.class) {
            try {
                ZonedDateTime now = now();
                List<User> users = os.users();
                Set<String> existing = new TreeSet<>();
                for (User u : users) existing.add(u.name());
                Set<String> have = new TreeSet<>(os.usersWithCrontab());
                List<CronHistory.LogEntry> log = CronHistory.entries(os.log(), now);

                // The site users (SiteUser): a site's cron goes into the crontab of its user, so it
                // runs with that user's privileges only. The page notes next to it which site it is.
                Map<String, String> sites = SiteUser.sitesByUser();
                // The sites and the accounts read once for the whole page (F69), not again for every job.
                SiteCron.Known known = SiteCron.known();
                JSONArray userList = new JSONArray();
                for (User u : users)
                    if (USER_PATTERN.matcher(u.name()).matches() && (offerable(u) || have.contains(u.name()))) {
                        JSONObject o = new JSONObject().put("name", u.name()).put("uid", u.uid()).put("hasCrontab", have.contains(u.name()));
                        String kind = readOnlyKind(u.name(), u.uid());
                        if (kind != null) o.put("readOnly", true).put("readOnlyKind", kind);
                        if (sites.containsKey(u.name())) o.put("site", sites.get(u.name()));
                        userList.put(o);
                    }

                JSONArray crontab = new JSONArray();
                int toMove = 0;
                for (String name : have) {
                    if (!USER_PATTERN.matcher(name).matches()) continue;
                    String text;
                    try {
                        text = os.read(name);
                    } catch (JailFiles.TooLarge e) {
                        // Shown, never parsed (F69): nothing can be done to it from the page.
                        String jail = JailCron.jailOf(name);
                        crontab.put(new JSONObject().put("user", name).put("version", "").put("lines", new JSONArray())
                                .put("withErrors", 0).put("misplaced", 0).put("jail", jail == null ? "" : jail).put("tooLarge", true)
                                .put("warning", I18n.tr("server.cronJobs.tooLargeToRead", Map.of("user", name, "kb", READ_CEILING / 1024))));
                        continue;
                    }
                    if (text == null) continue;
                    JSONObject c = crontab(name, text, now, log, known);
                    if (readOnlyUser(name)) {
                        User owner = null;
                        for (User u : users) if (u.name().equals(name)) owner = u;
                        c.put("readOnly", true).put("readOnlyKind", owner == null ? "root" : String.valueOf(readOnlyKind(name, owner.uid())));
                    }
                    toMove += c.optInt("misplaced");
                    if (!existing.contains(name))
                        c.put("orphan", true).put("warning", I18n.tr("server.cronJobs.orphan", Map.of("user", name)));
                    crontab.put(c);
                }

                JSONArray isSystem = new JSONArray();
                for (Map.Entry<String, String> f : os.isSystem().entrySet()) {
                    JSONArray lines = new JSONArray();
                    int index = 0;
                    for (Cron.Line r : Cron.read(f.getValue(), true)) {
                        if (r.kind == Cron.Line.Kind.JOB || r.kind == Cron.Line.Kind.VARIABLE) lines.put(Cron.json(r, index, now));
                        index++;
                    }
                    isSystem.put(new JSONObject().put("file", f.getKey()).put("lines", lines));
                }
                return ok(new JSONObject().put("zone", zone.get().getId()).put("now", ISO.format(now))
                        .put("emptyVersion", CronVersions.version(null)).put("toMove", toMove)
                        .put("users", userList).put("crontab", crontab).put("system", isSystem));
            } catch (Exception e) {
                LOGGER.log(Level.WARNING, "Reading the crontabs failed", e);
                return error(500, I18n.tr("server.cronJobs.readAllFailed", Map.of("error", kind(e))));
            }
        }
    }

    private static JSONObject crontab(String user, String text, ZonedDateTime now, List<CronHistory.LogEntry> log, SiteCron.Known known) {
        JSONArray lines = new JSONArray();
        int index = 0, withErrors = 0, misplaced = 0;
        for (Cron.Line r : Cron.read(text, false)) {
            JSONObject o = Cron.json(r, index++, now);
            if (r.kind == Cron.Line.Kind.JOB) {
                if (!r.job.errors.isEmpty()) withErrors++;
                if (putVerdict(o, SiteCron.judge(user, r.job.command, known))) misplaced++;
                String command = Cron.splitCommand(r.job.command)[0];
                for (int k = log.size() - 1; k >= 0; k--) {
                    CronHistory.LogEntry v = log.get(k);
                    if (v.user().equals(user) && v.command().equals(command)) { o.put("last", v.when()); break; }
                }
            }
            lines.put(o);
        }
        // Where it lives and runs (PHP-JAILS.md stage 5): a site's user's in the jail its PHP runs in, said on the page.
        String jail = JailCron.jailOf(user);
        return new JSONObject().put("user", user).put("version", CronVersions.version(text)).put("lines", lines)
                .put("withErrors", withErrors).put("misplaced", misplaced).put("jail", jail == null ? "" : jail);
    }

    /**
     * Writes onto a job which site it belongs to and whether it is in the right crontab;
     * true if it must be moved. The texts of blockers and warnings are translated here:
     * SiteCron stays without texts, so the tests can test it without the language files.
     */
    private static boolean putVerdict(JSONObject o, SiteCron.Verdict v) {
        if (v.site() == null) return false;
        o.put("site", v.site());
        if (v.siteUser() != null) o.put("siteUser", v.siteUser());
        if (v.blocker() != null) o.put("blocker", noteText(v.blocker()));
        if (v.warning() != null) o.put("warning", noteText(v.warning()));
        if (!v.misplaced()) return false;
        o.put("misplaced", true);
        return v.movable();
    }

    /** The text of a blocker or of a warning, in the language of the request. */
    static String noteText(SiteCron.Note n) {
        return switch (n.code()) {
            case SiteCron.PRIVILEGE -> I18n.tr("server.cronJobs.siteBlockedPrivilege", Map.of("cmd", n.detail()));
            case SiteCron.UNWRITABLE_LOG -> I18n.tr("server.cronJobs.siteLogWarning",
                    Map.of("file", n.detail(), "log", SiteUser.LOG_CRON));
            case SiteCron.UNTRUSTED_SOURCE -> I18n.tr("server.cronJobs.siteBlockedSource", Map.of("user", n.detail()));
            default -> I18n.tr("server.cronJobs.siteNotIsolated", Map.of("site", n.detail()));
        };
    }

    /** The text of the crontab, to edit it by hand. */
    public static Reply text(String name) {
        synchronized (CronManagement.class) {
            try {
                if (user(name) == null) return error(404, I18n.tr("server.cronJobs.noUser"));
                String t = os.read(name);
                return ok(new JSONObject().put("user", name).put("version", CronVersions.version(t)).put("text", t == null ? "" : t));
            } catch (Exception e) {
                LOGGER.log(Level.WARNING, "Reading the crontab of " + name + " failed", e);
                return error(500, I18n.tr("server.cronJobs.readFailed", Map.of("error", kind(e))));
            }
        }
    }

    /** A schedule explained, while it is being written. */
    public static Reply explain(String when) {
        if (when == null || when.isBlank()) return error(400, I18n.tr("server.cronJobs.noSchedule"));
        if (when.length() > Cron.MAX_WHEN || !printable(when)) return error(400, I18n.tr("server.cronJobs.badSchedule"));
        if (!when.equals(when.strip())) return error(400, I18n.tr("server.cronJobs.scheduleEdges"));
        return ok(Cron.explanation(when, now(), 5));
    }

    static Cron.Line jobAt(List<Cron.Line> lines, int index) {
        if (index < 0 || index >= lines.size() || lines.get(index).kind != Cron.Line.Kind.JOB)
            throw new Cron.ParseError(I18n.tr("server.cronJobs.notAJob"));
        return lines.get(index);
    }

    // ===================== Run now =====================

    static final class Run {
        final String id, session, user;
        final int index;
        final long start;
        volatile Process process;
        volatile boolean finished, stopped, expired, truncated;
        volatile int exitCode = -1;
        volatile long fine;
        volatile String error = "";
        private final ByteArrayOutputStream output = new ByteArrayOutputStream();

        Run(String id, String session, String user, int index, long start) {
            this.id = id; this.session = session; this.user = user; this.index = index; this.start = start;
        }

        synchronized void write(byte[] b, int n) {
            int space = MAX_OUTPUT - output.size();
            if (space <= 0) { truncated = true; return; }
            output.write(b, 0, Math.min(n, space));
            if (n > space) truncated = true;
        }

        synchronized JSONObject json() {
            long duration = (finished ? fine : clock.getAsLong()) - start;
            return new JSONObject().put("success", true).put("id", id).put("user", user).put("index", index)
                    .put("finished", finished).put("exitCode", exitCode).put("stopped", stopped).put("expired", expired)
                    .put("truncated", truncated).put("durationMs", Math.max(0, duration)).put("error", error)
                    .put("output", output.toString(StandardCharsets.UTF_8));
        }
    }

    static final Map<String, Run> runs = new ConcurrentHashMap<>();
    // The restart of the server waits for a run started from the panel (RunningWork): it ends within MAX_DURATION_MS.
    static {
        RunningWork.watch(() -> {
            for (Run e : runs.values())
                if (!e.finished) return RunningWork.described(I18n.tr("server.restartLock.cronRun", Map.of("user", e.user)), e.id);
            return null;
        });
    }

    // ===================== The real system =====================

    static final class RealOs implements OsAccess {
        private static final Path TABS = Path.of("/var/cron/tabs");
        private static final String HEADER = "# DO NOT EDIT THIS FILE - edit the master and reinstall.";

        /** True: a site's user's crontab is read and written in the jail its site's PHP runs in (JailCron). */
        private final boolean routed;

        RealOs(boolean routed) { this.routed = routed; }

        /** The jail a user's crontab lives in, or null for the server (always the server when not routed). */
        private String jail(String user) { return routed ? JailCron.jailOf(user) : null; }

        /** Files are read and written byte for byte (ISO-8859-1): untouched lines stay identical. */
        @Override public String read(String user) throws IOException {
            String v = jail(user);
            if (v != null) return JailCron.read(v, user);
            Path f = TABS.resolve(user);
            if (!Files.isRegularFile(f, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return null;
            String t = new String(JailFiles.readBytes(TABS, f, READ_CEILING), StandardCharsets.ISO_8859_1);
            // The three-line header that crontab writes at the top (crontab.c, NHEADER_LINES).
            // Only if it is really there: "crontab -l" would strip any first three comment lines.
            if (t.startsWith(HEADER + "\n")) {
                int da = 0;
                for (int k = 0; k < 3 && da >= 0; k++) {
                    int a = t.indexOf('\n', da);
                    if (a < 0 || t.charAt(da) != '#') break;
                    da = a + 1;
                }
                t = t.substring(da);
            }
            return t;
        }

        /**
         * crontab(1) with the text, as ISO-8859-1 bytes, on its input (none: /dev/null): what it wrote, or why it failed.
         * The output read beside the wait (Shell): until 18/12/2026 it was read to its end first, and the limit never
         * came; the input was written before anything was read.
         */
        static String run(List<String> command, String input, int seconds) throws IOException {
            String[] argv = command.toArray(new String[0]);
            java.time.Duration limit = java.time.Duration.ofSeconds(seconds);
            org.daemoxcp.web.util.Shell.Result r = input == null ? org.daemoxcp.web.util.Shell.run(limit, argv)
                    : org.daemoxcp.web.util.Shell.runWithBytes(limit, input.getBytes(StandardCharsets.ISO_8859_1), argv);
            String output = r.outputTrim();
            if (r.timedOut()) throw new IOException(command.get(0) + " did not answer");
            if (r.exitCode() == -3) throw new IOException("interrupted");
            if (r.exitCode() == -2) throw new IOException(command.get(0) + " not run");
            if (r.exitCode() != 0) throw new IOException(output.isEmpty() ? command.get(0) + " exited with " + r.exitCode() : output);
            return output;
        }

        @Override public void install(String user, String text) throws IOException {
            String v = jail(user);
            if (v != null) {
                // The jail's crontab(1) reads the jail's allow file: the user is in it before the install.
                JailCron.ensureAllow(v);
                JailCron.install(v, user, text);
                return;
            }
            run(List.of("/usr/bin/crontab", "-u", user, "-"), text, 30);
        }

        @Override public void remove(String user) throws IOException {
            String v = jail(user);
            if (v != null) {
                JailCron.remove(v, user);
                return;
            }
            // With input from /dev/null crontab does not ask for confirmation (it asks only a terminal).
            run(List.of("/usr/bin/crontab", "-u", user, "-r"), null, 30);
        }

        /** The users with a crontab where it lives: on the server, and (routed) in the jail each one's site runs in. */
        @Override public List<String> usersWithCrontab() throws IOException {
            List<String> n = new ArrayList<>();
            if (Files.isDirectory(TABS)) {
                try (DirectoryStream<Path> ds = Files.newDirectoryStream(TABS)) {
                    for (Path p : ds) {
                        String f = p.getFileName().toString();
                        if (!f.startsWith(".") && Files.isRegularFile(p) && jail(f) == null) n.add(f);
                    }
                }
            }
            if (routed) {
                for (String v : PhpJails.present())
                    for (String f : JailCron.users(v)) if (v.equals(jail(f)) && !n.contains(f)) n.add(f);
            }
            return n;
        }

        @Override public List<User> users() throws IOException {
            List<User> u = new ArrayList<>();
            for (String line : Files.readAllLines(Path.of("/etc/passwd"), StandardCharsets.ISO_8859_1)) {
                if (line.startsWith("#") || line.isBlank()) continue;
                String[] c = line.split(":", -1);
                if (c.length < 7) continue;
                try {
                    u.add(new User(c[0], Integer.parseInt(c[2]), Integer.parseInt(c[3]), c[5]));
                } catch (NumberFormatException ignored) { }
            }
            return u;
        }

        @Override public List<String> groups(String user) throws IOException {
            return List.of(run(List.of("/usr/bin/id", "-G", user), null, 10).split("\\s+"));
        }

        /** The server's cron log, and (routed) each jail's after it: a jail's cron logs in the jail. */
        @Override public String log() throws IOException {
            StringBuilder all = new StringBuilder(serverLog());
            if (routed) for (String v : PhpJails.present()) {
                String l = JailCron.log(v);
                if (!l.isEmpty()) all.append(all.length() == 0 || all.charAt(all.length() - 1) == '\n' ? "" : "\n").append(l);
            }
            return all.toString();
        }

        private static String serverLog() throws IOException {
            Path f = Path.of("/var/log/cron");
            if (!Files.isReadable(f)) return "";
            try (RandomAccessFile r = new RandomAccessFile(f.toFile(), "r")) {
                long n = r.length(), da = Math.max(0, n - 512 * 1024);
                r.seek(da);
                byte[] b = new byte[(int) (n - da)];
                r.readFully(b);
                String t = new String(b, StandardCharsets.ISO_8859_1);
                // A line cut in half at the top is of no use.
                return da > 0 && t.indexOf('\n') >= 0 ? t.substring(t.indexOf('\n') + 1) : t;
            }
        }

        @Override public Map<String, String> isSystem() throws IOException {
            Map<String, String> f = new LinkedHashMap<>();
            Path main = Path.of("/etc/crontab");
            if (Files.isRegularFile(main)) f.put(main.toString(), Files.readString(main, StandardCharsets.ISO_8859_1));
            for (String d : List.of("/etc/cron.d", "/usr/local/etc/cron.d")) {
                Path dir = Path.of(d);
                if (!Files.isDirectory(dir)) continue;
                List<Path> file = new ArrayList<>();
                try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
                    for (Path p : ds) if (!p.getFileName().toString().startsWith(".") && Files.isRegularFile(p)) file.add(p);
                }
                file.sort(null);
                for (Path p : file)
                    if (Files.size(p) <= MAX_TEXT) f.put(p.toString(), Files.readString(p, StandardCharsets.ISO_8859_1));
            }
            return f;
        }

        @Override public Process start(List<String> command, Map<String, String> environment, Path folder) throws IOException {
            ProcessBuilder pb = new ProcessBuilder(command).redirectErrorStream(true).directory(folder.toFile());
            pb.environment().clear();
            pb.environment().putAll(environment);
            return org.daemoxcp.web.util.Shell.start(pb);
        }
    }
}
