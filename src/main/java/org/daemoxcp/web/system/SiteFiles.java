package org.daemoxcp.web.system;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/**
 * A site's files touched by the site's own user, not by root (26/11/2026, stage 0 of PRIVILEGE-SEPARATION.md).
 *
 * <p>Before, the file manager and the site backups ran as root inside folders the site's PHP can write. A link
 * planted there turned the administrator's next action into an action of root wherever the link pointed: deleting a
 * folder emptied the link's target (measured on the VM with build 243), a write went through a folder swapped for a
 * link, and {@code zip -r} put whatever a link reached into the archive.
 *
 * <p>Now:
 * <ul>
 *   <li><b>who</b>: the site's user, whenever the site has one (its PHP runs as that user, so it is the one that can
 *       write there); root only for a site without, where nobody else writes. The site's user through
 *       {@code chroot -u -g -G /}, with its own group only, as the Cron page's "run now";</li>
 *   <li><b>how</b>: {@link SiteFilesWorker} in a process of its own (measured on the VM: 0.06 s to start), which never
 *       follows a link whoever runs it;</li>
 *   <li><b>the backup</b>: {@code zip -y} stores a link as a link. The site's user archives its folders; root adds
 *       {@code ssl/} only, which belongs to root and which the site cannot read;</li>
 *   <li><b>what the panel keeps of the sites</b> (the site backups, the SQL dumps, the SQL files to import): folders
 *       0700 and files 0600 of root. Before they were 0755 and 0644, under /home/panel, which every site's user can
 *       cross: one site's PHP could read the others' backups (their wp-config.php, their private keys) and every
 *       database's dump.</li>
 * </ul>
 */
public final class SiteFiles {

    private static final Logger LOGGER = Logger.getLogger(SiteFiles.class.getName());

    /** The site backups, as WebsiteBackupsApi has always kept them. */
    public static final String WEBSITE_BACKUPS = VirtualHost.SITES_ROOT + "/websites_backups";
    /** The copy of a file the file manager overwrites: in the site's folder, outside public_html. */
    static final String FILE_COPIES = "filemanager_backups";
    static final String ZIP = "/usr/local/bin/zip";

    /** Who runs the operations of a site: a user of its own, or root (user null). */
    public record Runner(String user, int uid, int gid) {
        boolean root() { return user == null; }
    }

    /** What a command gave back. */
    record Outcome(int exit, byte[] out, boolean timedOut) {}

    /** Runs a command: the real one, or a fake in the tests. */
    interface Launcher {
        Outcome run(List<String> argv, Map<String, String> env, byte[] stdin, Path stdoutTo, Duration timeout) throws IOException;
    }

    static Launcher launcher = SiteFiles::launch;
    /** The worker's classes: this process's, or a copy the site's user can read (the tests, which run from /root). */
    static String classPath = null;

    private SiteFiles() {}

    // ===================== who =====================

    /**
     * The site's user whenever the site has one, wherever its PHP runs; root only for a site without a user of its own,
     * where nobody else writes. Until the security review of 01/12/2026 (F20, F21, F55) only a site whose pool file was
     * found got its user, the jail's pool read in the jail: the jail's root removed it (or put a link there) and the
     * file manager and the backups ran as root in the folders that jail writes. Nothing of the jail decides it now.
     */
    public static Runner runnerFor(String domain) {
        Optional<SiteUser.User> u = SiteUser.siteUserOf(domain);
        if (u.isPresent()) return new Runner(u.get().name(), u.get().uid(), u.get().gid());
        return new Runner(null, 0, 0);
    }

    /** The prefix that turns a command into the site user's: its uid, its group, no other group. */
    static List<String> as(Runner r) {
        if (r.root()) return List.of();
        return List.of("/usr/sbin/chroot", "-u", String.valueOf(r.uid()), "-g", String.valueOf(r.gid()),
                "-G", String.valueOf(r.gid()), "/");
    }

    /** The worker's command line: the java and the classes of this process, small and quick to start. */
    static List<String> workerArgv(Runner r, List<String> args) {
        List<String> argv = new ArrayList<>(as(r));
        argv.addAll(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-XX:TieredStopAtLevel=1", "-XX:+UseSerialGC", "-XX:-UsePerfData", "-Xmx96m", "-Xss1m",
                "-cp", classPath != null ? classPath : System.getProperty("java.class.path"), SiteFilesWorker.class.getName()));
        argv.addAll(args);
        return argv;
    }

    /** A clean environment: nothing of root's, file names in UTF-8. */
    static Map<String, String> environment() {
        Map<String, String> env = new TreeMap<>();
        env.put("PATH", "/sbin:/bin:/usr/sbin:/usr/bin:/usr/local/sbin:/usr/local/bin");
        env.put("LANG", "C.UTF-8");
        env.put("LC_ALL", "C.UTF-8");
        return env;
    }

    public static Path siteFolder(String domain) {
        return SiteUser.sites.resolve(domain);
    }

    public static Path publicHtml(String domain) {
        return siteFolder(domain).resolve("public_html");
    }

    // ===================== the file manager =====================

    /** The operations that need the copies' folder: the previous versions, and the files on their way in. */
    private static final Set<String> WITH_COPIES = Set.of("save", "upload", "upload_stop", "versions", "read_version");
    /** The operations that may go through a whole tree, or a large file ({@link #mayTakeLong}). */
    static final Set<String> LONG = Set.of("delete", "chmod", "copy", "extract");

    /** The most a short operation has. */
    private static final Duration SHORT = Duration.ofSeconds(60);

    /** Whether this one may take long: a deletion or a change of permissions of one entry alone does not. */
    static boolean mayTakeLong(String op, JSONObject options) {
        if (!LONG.contains(op)) return false;
        if (op.equals("delete")) return options == null || !options.optBoolean("single");
        return !op.equals("chmod") || options == null || options.optBoolean("inside");
    }

    /** Of those, the ones that make something new: under a name of its own until it is whole (SiteFilesWorker.MAKING_PREFIX). */
    private static final Set<String> MAKES = Set.of("copy", "extract");

    /** {@link #call(String, String, String, String, JSONObject, byte[])} without options. */
    public static JSONObject call(String domain, String op, String rel, String name, byte[] content) {
        return call(domain, op, rel, name, null, content);
    }

    /**
     * One operation of the file manager on a site (SiteFilesWorker.run lists them), with its options when it has some.
     * The answer is the worker's JSON; a refusal carries a {@code code} (SiteFilesWorker), which FilesApi turns into a
     * sentence.
     */
    public static JSONObject call(String domain, String op, String rel, String name, JSONObject options, byte[] content) {
        // A site the panel serves, not any folder of /home/panel with a name of that shape (config, database...).
        if (!VirtualHost.exists(domain)) return SiteFilesWorker.refusal("site");
        Runner r = runnerFor(domain);
        List<String> args = new ArrayList<>(List.of(op, publicHtml(domain).toString(), rel == null ? "" : rel,
                name == null ? "" : name, r.root() ? "shared" : "private"));
        if (WITH_COPIES.contains(op) || options != null) {
            Path copies = WITH_COPIES.contains(op) ? copiesFolder(domain, r) : null;
            args.add(copies == null ? "" : copies.toString());
        }
        String making = null;
        Set<String> onTheirWay = SHOWS.contains(op) ? FilesBeingMade.of(domain) : null;
        // A search stops at a number of things found: the ones on their way are told to it, not only taken away after.
        if (op.equals("find") && !onTheirWay.isEmpty()) {
            args.add("");
            args.add(new JSONObject().put("without", new org.json.JSONArray(onTheirWay)).toString());
        }
        if (options != null) {
            JSONObject o = new JSONObject(options.toString());
            if (MAKES.contains(op)) {
                FilesBeingMade.begins(making = SiteFilesWorker.newMakingName(), domain, o.optString("to", ""));
                o.put("making", making);
            }
            args.add(o.toString());
        }
        // A long one is a job (FileJobs): nobody waits for it, and an hour is more than its limits of size and number take.
        Duration timeout = mayTakeLong(op, options) ? Duration.ofHours(1) : SHORT;
        boolean answered = false;
        try {
            Outcome o = launcher.run(workerArgv(r, args), environment(), content == null ? new byte[0] : content, null, timeout);
            if (o.timedOut()) return SiteFilesWorker.refusal("timeout");
            String out = new String(o.out(), StandardCharsets.UTF_8).strip();
            if (!out.startsWith("{")) {
                LOGGER.warning("[SiteFiles] " + op + " on " + domain + ": no answer from the worker, exit " + o.exit());
                return SiteFilesWorker.refusal("failed").put("message", "exit " + o.exit());
            }
            answered = true;
            JSONObject answer = new JSONObject(out);
            if (answer.optBoolean(SiteFilesWorker.LEFT_BEHIND)) leftBehind(domain, making);
            return onTheirWay == null ? answer : without(answer, onTheirWay, domain);
        } catch (Exception e) {
            LOGGER.warning("[SiteFiles] " + op + " on " + domain + ": " + e.getClass().getSimpleName());
            return SiteFilesWorker.refusal("failed").put("message", e.getClass().getSimpleName());
        } finally {
            if (making != null) {
                boolean gone = answered || dropMaking(domain, options.optString("to", ""), making);
                // Cut by the panel's stop: the next start removes it.
                if (gone || !FileJobs.stopping()) {
                    if (!gone) leftBehind(domain, making);
                    FilesBeingMade.over(making);
                }
            }
        }
    }

    /** At the service's start (RootPartStart): what a copy or an archive cut by the stop of before had begun, removed. */
    public static void leftoversAtBoot() { FilesBeingMade.atBoot(); }

    /** The operations that show names, where what is being made is not one yet. */
    private static final Set<String> SHOWS = Set.of("list", "find");

    /**
     * A list or a search without what the panel is making right now: what was on its way when the worker started, or is now.
     * Anything else by such a name is shown: a site could hide its files by it, and what a power cut left is to delete.
     */
    private static JSONObject without(JSONObject answer, Set<String> names, String domain) {
        names.addAll(FilesBeingMade.of(domain));
        org.json.JSONArray all = answer.optJSONArray("entries");
        if (names.isEmpty() || all == null) return answer;
        org.json.JSONArray shown = new org.json.JSONArray();
        for (int i = 0; i < all.length(); i++) {
            JSONObject e = all.getJSONObject(i);
            if (java.util.Collections.disjoint(names, List.of(e.optString("path", e.optString("name", "")).split("/")))) shown.put(e);
        }
        return answer.put("entries", shown);
    }

    private static void leftBehind(String domain, String making) {
        LOGGER.warning("[SiteFiles] what was being made on " + domain + " was not removed: " + making + ", in the file manager, to delete");
    }

    /**
     * What a worker that never answered (stopped, out of memory, killed) was making, removed by the same user: true when
     * nothing of it is there. Not begun while the panel is stopping.
     */
    static boolean dropMaking(String domain, String to, String making) {
        if (FileJobs.stopping()) return false;
        Runner r = runnerFor(domain);
        try {
            Outcome o = launcher.run(workerArgv(r, List.of("drop_making", publicHtml(domain).toString(), to, making, r.root() ? "shared" : "private")),
                    environment(), new byte[0], null, Duration.ofMinutes(30));
            return new String(o.out(), StandardCharsets.UTF_8).contains("\"success\":true");
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * The folder of the copies of overwritten files, made by root when missing (the site's folder belongs to root,
     * and the site's user cannot make it), and the site user's: one root made before the site was isolated is given
     * to it (chown -h, which never follows a link). Null when it cannot be used: it is a link, or not a folder; the
     * file is saved anyway, and the answer says that no copy was made.
     */
    static Path copiesFolder(String domain, Runner r) {
        Path f = siteFolder(domain).resolve(FILE_COPIES);
        try {
            if (!Files.exists(f, LinkOption.NOFOLLOW_LINKS))
                Files.createDirectory(f, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwxr-x---")));
            PosixFileAttributes a = Files.readAttributes(f, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!a.isDirectory()) return null;
            if (!r.root() && !r.user().equals(a.owner().getName()))
                run(List.of("/usr/sbin/chown", "-h", r.user() + ":www", f.toString()), Duration.ofSeconds(30));
            return f;
        } catch (Exception e) {
            LOGGER.warning("[SiteFiles] the copies folder of " + domain + " is not usable: " + e.getClass().getSimpleName());
            return null;
        }
    }

    // ===================== the site backup =====================

    /**
     * Who archives what: the site's user everything at the top of the site's folder but {@code ssl}, root only
     * {@code ssl} (its own folder, which the site cannot read); root everything for a site without a user of its own.
     * Links at the top are archived as links by the pass they fall in. Pure.
     */
    static List<List<String>> zipPasses(List<String> topEntries, boolean siteHasUser) {
        List<String> site = new ArrayList<>(), root = new ArrayList<>();
        for (String e : topEntries) {
            // The copies of its MySQL accounts' certificates: the panel makes them again, and a key never travels in an
            // archive (MYSQL-ACCOUNT-CERTS.md stage 3).
            if (e.equals(SiteUser.MYSQL_TLS)) continue;
            if (!siteHasUser || e.equals("ssl")) root.add(e);
            else site.add(e);
        }
        return List.of(site, root);
    }

    /**
     * The archive of a site's folder, into {@code archive} (a new file, 0600), there only once whole (HalfMade). The archive keeps links as links
     * ({@code zip -y}). Exit 18 of zip (a file it could not read) is not an error: the answer says {@code skipped}.
     */
    public static JSONObject zip(String domain, Path file) {
        // Only a site the panel serves. Until 28/11/2026 any folder of /home/panel whose name had a site's shape was
        // archived, by root: "config" gave the panel's secrets file (the MySQL root password, the keys) to whoever
        // could make a backup, the operator role included (measured on the VM).
        if (!VirtualHost.exists(domain)) return SiteFilesWorker.refusal("site");
        Path site = siteFolder(domain);
        try {
            BasicFileAttributes a = Files.readAttributes(site, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!a.isDirectory()) return SiteFilesWorker.refusal("site");
        } catch (IOException e) {
            return SiteFilesWorker.refusal("site");
        }
        Runner r = runnerFor(domain);
        List<String> top = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(site)) {
            for (Path p : ds) top.add(p.getFileName().toString());
        } catch (IOException e) {
            return SiteFilesWorker.refusal("failed").put("message", e.getClass().getSimpleName());
        }
        java.util.Collections.sort(top);
        List<List<String>> passes = zipPasses(top, !r.root());
        boolean skipped = false;
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return SiteFilesWorker.refusal("exists");
        Path archive;
        try {
            archive = HalfMade.start(file);
        } catch (IOException e) {
            return SiteFilesWorker.refusal("failed").put("message", e.getClass().getSimpleName());
        }
        try {
            Files.createFile(archive, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            // First pass to the standard output, into the archive root opened: the site's user never writes in the
            // backups' folder. The second one, root's, updates the archive in place.
            List<String> first = passes.get(0).isEmpty() ? passes.get(1) : passes.get(0);
            Runner firstRunner = passes.get(0).isEmpty() ? new Runner(null, 0, 0) : r;
            Outcome o = launcher.run(zipArgv(firstRunner, site, "-", first), environment(), new byte[0], archive, Duration.ofHours(3));
            if (o.timedOut() || (o.exit() != 0 && o.exit() != 18)) return zipFailed(file, o);
            skipped = o.exit() == 18;
            if (!passes.get(0).isEmpty() && !passes.get(1).isEmpty()) {
                o = launcher.run(zipArgv(new Runner(null, 0, 0), site, archive.toString(), passes.get(1)), environment(), new byte[0], null, Duration.ofHours(1));
                if (o.timedOut() || (o.exit() != 0 && o.exit() != 18)) return zipFailed(file, o);
                skipped |= o.exit() == 18;
            }
            // zip keeps the archive's mode when it updates it (measured on the VM): it stays 0600.
            HalfMade.done(file);
            return new JSONObject().put("success", true).put("skipped", skipped).put("asUser", r.root() ? "root" : r.user());
        } catch (Exception e) {
            HalfMade.drop(file);
            return SiteFilesWorker.refusal("failed").put("message", e.getClass().getSimpleName());
        }
    }

    /** zip in the site's folder ({@code env -C}: chroot moves to /), links kept as links, quietly. */
    static List<String> zipArgv(Runner r, Path site, String archive, List<String> entries) {
        List<String> argv = new ArrayList<>(as(r));
        argv.addAll(List.of("/usr/bin/env", "-C", site.toString(), ZIP, "-q", "-r", "-y", archive, "--"));
        argv.addAll(entries);
        return argv;
    }

    private static JSONObject zipFailed(Path file, Outcome o) {
        HalfMade.drop(file);
        String out = new String(o.out(), StandardCharsets.UTF_8).strip();
        return SiteFilesWorker.refusal(o.timedOut() ? "timeout" : "failed")
                .put("message", "zip exit " + o.exit() + (out.isEmpty() ? "" : ": " + (out.length() > 300 ? out.substring(0, 300) : out)));
    }

    // ===================== what the panel keeps of the sites =====================

    /** The folders with copies of the sites' data: the backups, the SQL dumps, the SQL files to import. */
    public static List<Path> privateFolders() {
        // sql_exports and sql_imports are the work part's since ROOT-REDUCTION.md stage 5 (WorkPart.prepareFiles).
        return List.of(Path.of(WEBSITE_BACKUPS));
    }

    /** The folder of the jar, where the SQL folders have always been. */
    static Path panelFolder() {
        try {
            Path jar = Path.of(SiteFiles.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            return jar.getParent();
        } catch (Exception e) {
            return Path.of(".").toAbsolutePath().normalize();
        }
    }

    /** A private folder of root, made when missing: 0700. */
    public static Path privateFolder(Path folder) throws IOException {
        if (!Files.exists(folder, LinkOption.NOFOLLOW_LINKS))
            Files.createDirectories(folder, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        return folder;
    }

    static final Set<PosixFilePermission> FOLDER_0700 = PosixFilePermissions.fromString("rwx------");
    static final Set<PosixFilePermission> FILE_0600 = PosixFilePermissions.fromString("rw-------");

    /**
     * At every start: those folders 0700 and the files directly in them 0600, when they belong to root. A link is
     * never followed; anything that is not root's is left as it is and named in the log. Changes nothing the second
     * time. The lines say what changed.
     */
    public static List<String> privateFoldersAtBoot() {
        return privateFoldersAtBoot(privateFolders());
    }

    static List<String> privateFoldersAtBoot(List<Path> folders) {
        List<String> changed = new ArrayList<>();
        for (Path f : folders) {
            try {
                if (!Files.exists(f, LinkOption.NOFOLLOW_LINKS)) continue;
                PosixFileAttributes a = Files.readAttributes(f, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!a.isDirectory() || !"root".equals(a.owner().getName())) {
                    LOGGER.warning("[SiteFiles] " + f + " is not a folder of root: left as it is");
                    continue;
                }
                if (!a.permissions().equals(FOLDER_0700)) {
                    Files.setPosixFilePermissions(f, FOLDER_0700);
                    changed.add(f + " 0700");
                }
                try (DirectoryStream<Path> ds = Files.newDirectoryStream(f)) {
                    for (Path p : ds) {
                        PosixFileAttributes c = Files.readAttributes(p, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                        if (!c.isRegularFile() || !"root".equals(c.owner().getName())) continue;
                        if (!c.permissions().equals(FILE_0600)) {
                            Files.setPosixFilePermissions(p, FILE_0600);
                            changed.add(p + " 0600");
                        }
                    }
                }
            } catch (IOException e) {
                LOGGER.warning("[SiteFiles] " + f + ": " + e.getClass().getSimpleName());
            }
        }
        for (String c : changed) LOGGER.info("[SiteFiles] only root reads it now: " + c);
        return changed;
    }

    // ===================== running =====================

    private static Outcome run(List<String> argv, Duration timeout) throws IOException {
        return launcher.run(argv, environment(), new byte[0], null, timeout);
    }

    /** The real launcher: no shell, a clean environment, the standard output to memory or to a file. */
    static Outcome launch(List<String> argv, Map<String, String> env, byte[] stdin, Path stdoutTo, Duration timeout) throws IOException {
        ProcessBuilder pb = new ProcessBuilder(argv);
        pb.environment().clear();
        pb.environment().putAll(env);
        pb.redirectErrorStream(stdoutTo == null);
        if (stdoutTo != null) {
            pb.redirectOutput(stdoutTo.toFile());
            pb.redirectError(ProcessBuilder.Redirect.DISCARD);
        }
        Process p = org.daemoxcp.web.util.Shell.start(pb);
        // A short one ends by itself, and is let end: it may be writing a file in its place.
        boolean lasts = timeout.compareTo(SHORT) > 0;
        if (lasts) RUNNING.add(p);
        try {
            // Started while the panel was stopping, after the others were stopped.
            if (lasts && FileJobs.stopping()) org.daemoxcp.web.util.ProcessStop.force(p);
            return outcome(p, stdin, stdoutTo, timeout);
        } finally {
            RUNNING.remove(p);
        }
    }

    /** The programs at work now on the sites' files that may last. */
    private static final Set<Process> RUNNING = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** The panel stopping: they are stopped too (FileJobs). */
    static void stopRunning() { RUNNING.forEach(org.daemoxcp.web.util.ProcessStop::force); }

    private static Outcome outcome(Process p, byte[] stdin, Path stdoutTo, Duration timeout) {
        Thread feeder = new Thread(() -> {
            try (OutputStream in = p.getOutputStream()) {
                in.write(stdin);
            } catch (IOException ignored) { /* the process did not read it all */ }
        }, "site-files-stdin");
        feeder.setDaemon(true);
        feeder.start();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Thread reader = null;
        if (stdoutTo == null) {
            reader = new Thread(() -> {
                try (InputStream is = p.getInputStream()) {
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = is.read(buf)) > 0) {
                        synchronized (out) { if (out.size() < 64 * 1024 * 1024) out.write(buf, 0, n); }
                    }
                } catch (IOException ignored) { /* the process ended */ }
            }, "site-files-stdout");
            reader.setDaemon(true);
            reader.start();
        }
        boolean ended;
        try {
            ended = p.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            ended = false;
        }
        if (!ended) {
            org.daemoxcp.web.util.ProcessStop.force(p);
            return new Outcome(-1, new byte[0], true);
        }
        if (reader != null) {
            try { reader.join(5000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        synchronized (out) { return new Outcome(p.exitValue(), out.toByteArray(), false); }
    }
}
