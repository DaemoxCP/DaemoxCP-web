package org.daemoxcp.web.system;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import org.daemoxcp.web.i18n.I18n;

/**
 * A job run now, as cron would run it (its user, its variables, its folder, its shell), in a job of its own the
 * page follows, with a time limit; stopped on request.
 *
 * <p>Split out of {@link CronManagement} (CLASS-SPLIT.md, stage 4).
 */
public final class CronRuns {

    private CronRuns() {}

    static final int MAX_RUNS = 3;
    static final long MAX_DURATION_MS = TimeUnit.MINUTES.toMillis(30);
    static final long KEEP_RUNS_MS = TimeUnit.HOURS.toMillis(1);
    /** The PATH of the FreeBSD "default" login class, which cron gives to jobs without a PATH. */
    static final String PATH_CRON = "/sbin:/bin:/usr/sbin:/usr/bin:/usr/local/sbin:/usr/local/bin";
    /** Where the runs happen. The tests run them right away. */
    static Executor executor = job -> {
        Thread t = new Thread(job, "cron-run-now");
        t.setDaemon(true);
        t.start();
    };

    private static final SecureRandom RANDOM = new SecureRandom();

    /** Whether the job's folder exists; a test answers for its own paths. */
    static java.util.function.Predicate<Path> folderExists = Files::isDirectory;

    private static void cleanUp() {
        long now = CronManagement.clock.getAsLong();
        CronManagement.runs.values().removeIf(e -> e.finished && now - e.fine > KEEP_RUNS_MS);
    }

    /**
     * How cron prepares the job: environment, directory, shell, command and input (do_command.c). {@code environment} is
     * the job's: it is in {@code argv}, after the drop to the user, never in the environment of the root chroot.
     */
    record Prepared(List<String> argv, Map<String, String> environment, Path folder, String input) {}

    static Prepared prepare(CronManagement.User u, List<String> groups, List<Cron.Line> lines, int index) {
        return prepare(u, groups, lines, index, JailCron.jailOf(u.name()));
    }

    /**
     * As above, in the jail of that version when {@code jail} is one (PHP-JAILS.md stage 5): the job runs where its
     * crontab lives, as the jail's cron would run it, {@code jexec -U <user> <jail>} then the same {@code env -i -C}
     * (jexec drops to the jail's user with the jail's groups; the environment it gets is RunAs.environment(), the job's
     * is set after the drop).
     */
    static Prepared prepare(CronManagement.User u, List<String> groups, List<Cron.Line> lines, int index, String jail) {
        Map<String, String> crontab = new LinkedHashMap<>();
        for (int k = 0; k < index; k++)
            if (lines.get(k).kind == Cron.Line.Kind.VARIABLE) crontab.put(lines.get(k).name, lines.get(k).value);
        String homeDir = u.home() == null || u.home().isEmpty() ? "/" : u.home();
        Map<String, String> env = new TreeMap<>();
        env.put("PATH", PATH_CRON + ":" + homeDir + "/bin");
        env.putAll(crontab);
        env.putIfAbsent("SHELL", "/bin/sh");
        env.put("LOGNAME", u.name());
        env.put("USER", u.name());
        env.putIfAbsent("HOME", homeDir);
        String home = crontab.getOrDefault("HOME", "");
        Path folder = Path.of(!home.isEmpty() ? home : homeDir);
        // In a jail the folder is the same path below the jail's root (a site's folder is mounted there at its path).
        Path seen = jail == null || !folder.isAbsolute() ? folder : PhpJails.path(jail).resolve(folder.toString().substring(1));
        if (!folder.isAbsolute() || !folderExists.test(seen)) folder = Path.of("/");
        String[] split = Cron.splitCommand(lines.get(index).job.command);
        // chroot runs as root until it drops to the user, and the dynamic linker reads LD_PRELOAD and its kin while it
        // is still root: the crontab's variables are not its environment (it gets RunAs.environment()). They are set
        // after the drop by env -i, which also enters the folder as the user (-C), as cron does with HOME (measured on
        // the VM 28/11/2026: LD_PRELOAD in a site's crontab ran the site's library as uid 0; and chroot(8) itself goes
        // to "/", so before this the job ran in "/", not in HOME).
        List<String> argv = jail != null
                ? new ArrayList<>(List.of("/usr/sbin/jexec", "-U", u.name(), PhpJails.jailName(jail)))
                : new ArrayList<>(RunAs.prefix(String.valueOf(u.uid()), String.valueOf(u.gid()), String.join(",", groups)));
        argv.addAll(RunAs.afterDrop(folder.toString(), env, List.of(env.get("SHELL"), "-c", split[0])));
        return new Prepared(List.copyOf(argv), env, folder, split[1]);
    }

    public static CronManagement.Reply run(String session, String panelUser, String name, String versionRead, int index) {
        synchronized (CronManagement.class) {
            CronManagement.Reply readOnly = CronManagement.readOnly(name);
            if (readOnly != null) return readOnly;
            try {
                cleanUp();
                CronManagement.User u = CronManagement.user(name);
                if (u == null) return CronManagement.error(404, I18n.tr("server.cronJobs.noUser"));
                String t = CronManagement.os.read(name);
                if (versionRead == null || !CronVersions.version(t).equals(versionRead))
                    return CronManagement.error(409, I18n.tr("server.cronJobs.changedReload", Map.of("user", name)));
                List<Cron.Line> lines = Cron.read(t, false);
                Cron.Line r;
                try {
                    r = CronManagement.jobAt(lines, index);
                } catch (Cron.ParseError e) {
                    return CronManagement.error(400, e.getMessage());
                }
                if (!r.job.valid()) return CronManagement.error(400, I18n.tr("server.cronJobs.fixBeforeRun"));
                long running = CronManagement.runs.values().stream().filter(e -> !e.finished).count();
                if (running >= MAX_RUNS)
                    return CronManagement.error(429, I18n.tr("server.cronJobs.tooManyRuns", Map.of("n", running)));
                List<String> groups = new ArrayList<>();
                for (String g : CronManagement.os.groups(name)) if (g.matches("\\d{1,10}")) groups.add(g);
                if (groups.isEmpty()) groups.add(String.valueOf(u.gid()));
                Prepared p;
                try {
                    p = prepare(u, groups, lines, index);
                } catch (IllegalArgumentException e) {
                    return CronManagement.error(400, I18n.tr("server.cronJobs.badShell"));
                }

                byte[] b = new byte[32];
                RANDOM.nextBytes(b);
                CronManagement.Run e = new CronManagement.Run(HexFormat.of().formatHex(b), session, name, index, CronManagement.clock.getAsLong());
                CronManagement.runs.put(e.id, e);
                Process proc;
                try {
                    proc = CronManagement.os.start(p.argv(), RunAs.environment(), Path.of("/"));
                } catch (IOException ex) {
                    CronManagement.LOGGER.log(Level.WARNING, "Starting a job of " + name + " failed", ex);
                    e.error = I18n.tr("server.cronJobs.startFailed", Map.of("error", CronManagement.kind(ex)));
                    e.fine = CronManagement.clock.getAsLong();
                    e.finished = true;
                    return new CronManagement.Reply(202, e.json());
                }
                e.process = proc;
                CronManagement.LOGGER.info("Cron of " + name + ": job on line " + index + " run now (" + panelUser + ")");
                final Prepared ready = p;
                executor.execute(() -> follow(e, proc, ready.input()));
                return new CronManagement.Reply(202, e.json());
            } catch (Exception ex) {
                CronManagement.LOGGER.log(Level.WARNING, "Running a job of " + name + " failed", ex);
                return CronManagement.error(500, I18n.tr("server.cronJobs.runFailed", Map.of("error", CronManagement.kind(ex))));
            }
        }
    }

    /** Writes the input, collects the output, stops the job if it exceeds the maximum time. */
    private static void follow(CronManagement.Run e, Process proc, String input) {
        Thread reader = new Thread(() -> {
            try (InputStream in = proc.getInputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) e.write(buf, n);
            } catch (IOException ignored) { /* the process has finished or has been stopped */ }
        }, "cron-run-now-output");
        reader.setDaemon(true);
        reader.start();
        try {
            try (OutputStream os = proc.getOutputStream()) {
                if (input != null) os.write(input.getBytes(StandardCharsets.ISO_8859_1));
            } catch (IOException ignored) { /* the command does not read the input */ }
            if (!proc.waitFor(MAX_DURATION_MS, TimeUnit.MILLISECONDS)) {
                e.expired = true;
                kill(proc);
                proc.waitFor(10, TimeUnit.SECONDS);
            }
            reader.join(5000);
            e.exitCode = proc.isAlive() ? -1 : proc.exitValue();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } finally {
            e.fine = CronManagement.clock.getAsLong();
            e.finished = true;
        }
    }

    /** The process and the ones it launched: first gently, then by force. */
    private static void kill(Process p) {
        p.descendants().forEach(ProcessHandle::destroy);
        p.destroy();
        Thread t = new Thread(() -> {
            try {
                if (!p.waitFor(5, TimeUnit.SECONDS)) {
                    p.descendants().forEach(ProcessHandle::destroyForcibly);
                    p.destroyForcibly();
                }
            } catch (InterruptedException ignored) { }
        }, "cron-run-now-stop");
        t.setDaemon(true);
        t.start();
    }

    /** How far a run has got. Only the session that started it can see it. */
    public static CronManagement.Reply runStatus(String session, String id) {
        cleanUp();
        CronManagement.Run e = id == null ? null : CronManagement.runs.get(id);
        if (e == null || !e.session.equals(session)) return CronManagement.error(404, I18n.tr("server.cronJobs.unknownRun"));
        return new CronManagement.Reply(200, e.json());
    }

    public static CronManagement.Reply stop(String session, String id) {
        CronManagement.Run e = id == null ? null : CronManagement.runs.get(id);
        if (e == null || !e.session.equals(session)) return CronManagement.error(404, I18n.tr("server.cronJobs.unknownRun"));
        if (!e.finished && e.process != null) {
            e.stopped = true;
            kill(e.process);
        }
        return new CronManagement.Reply(200, e.json());
    }
}
