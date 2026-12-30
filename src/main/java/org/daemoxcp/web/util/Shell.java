package org.daemoxcp.web.util;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Ported from DaemoxCP Mail (util.Shell), where every system command goes through it.
 *
 * Centralized helper for running shell commands.
 *
 * Replaces dozens of repeated patterns:
 *   ProcessBuilder pb = new ProcessBuilder("sh", "-c", cmd);
 *   pb.redirectErrorStream(true);
 *   Process p = pb.start();
 *   String out = new String(p.getInputStream().readAllBytes(), UTF_8);
 *   p.waitFor(N, TimeUnit.SECONDS);
 *
 * Typical usage:
 *
 *   var r = Shell.run(Duration.ofSeconds(30),
 *                     "/usr/sbin/service", "fail2ban", "restart");
 *   if (r.success()) {
 *       LOGGER.info("OK: " + r.output());
 *   } else {
 *       LOGGER.warning("FAIL exit=" + r.exitCode() + " out=" + r.output());
 *   }
 *
 *   // For commands I want to pass to sh -c (e.g. with redirects, pipes, etc.):
 *   var r = Shell.runShell(Duration.ofSeconds(10),
 *                          "fail2ban-client status | grep Active");
 *
 * Features:
 *  - Timeout ALWAYS honoured (the process is killed if it exceeds it)
 *  - stdout + stderr unified in the output (redirectErrorStream)
 *  - Explicit UTF-8 charset (no encoding surprises)
 *  - Never a NullPointerException -- output is always a non-null string
 *  - Separate timedOut flag to tell failures apart from timeouts
 *
 * SECURITY: use {@link #run(Duration, String...)} with separate arguments
 * when possible. Only {@link #runShell(Duration, String)} accepts a
 * single string that is passed to {@code sh -c} -- dangerous if it contains
 * unsanitized user input (shell injection).
 */
public final class Shell {

    private static final Logger LOGGER = Logger.getLogger(Shell.class.getName());

    /** Default timeout if not specified. */
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(30);

    private Shell() {} // no instances

    /**
     * The web part of the separated panel runs no system command (stage 5 of PRIVILEGE-SEPARATION.md, 27/11/2026).
     *
     * <p>Measured on the VM with DTrace, through a restart and every Chrome flow: of its own code the web part ran only
     * {@code route -n get} at its start (Outbound), and the root part now hands it that answer. So in the web part every
     * command stops here, before it starts, and the log names the program. The operating system would deny it anything
     * that needs root anyway; this makes an operation forgotten in the web part show up at once. Every process of the
     * panel starts here ({@link #start}, {@link #startPipeline}): ProcessStartsTest fails on any other start in the
     * sources. A library can still start one of its own: the SQLite driver runs {@code uname -o} once, when it loads its
     * native library (measured with the flight recorder's jdk.ProcessStart).
     */
    private static volatile boolean webPart;

    /** At the start of the web part, before anything else. There is no going back. */
    public static void webPartOnly() {
        webPart = true;
    }

    /** True in the web part. */
    public static boolean inWebPart() {
        return webPart;
    }

    /**
     * The work part (ROOT-REDUCTION.md, 29/11/2026) runs only the programs its areas need, named here by their absolute
     * path, with the area; nothing else, and never a shell (which would run anything). Stage 5, the SQL pages: the mysql
     * client, mysqldump and pv (MysqlClient).
     */
    private static volatile boolean workPart;

    /** The programs the work part may start, by absolute path. */
    public static final java.util.Set<String> WORK_PART_PROGRAMS = java.util.Set.of(
            "/usr/local/bin/mysql", "/usr/local/bin/mysqldump", "/usr/local/bin/pv",
            // Stage 4, the Kafka page's topics: Kafka's own command line.
            "/usr/local/share/java/kafka/bin/kafka-topics.sh",
            // Stage 4b, a new connector's snapshot followed: Kafka Connect's offsets, read with Kafka's own consumer.
            "/usr/local/share/java/kafka/bin/kafka-console-consumer.sh");

    /** At the start of the work part, before anything else. There is no going back. */
    public static void workPartOnly() {
        workPart = true;
    }

    /** True in the work part. */
    public static boolean inWorkPart() {
        return workPart;
    }

    /**
     * Stops a command in the web part or in the work part, before it starts. The log names the program only: the
     * arguments can be secret.
     */
    static void allowed(List<String> cmd) {
        if (!webPart && !workPart) return;
        if (workPart && !webPart && cmd != null && !cmd.isEmpty() && WORK_PART_PROGRAMS.contains(cmd.get(0))) return;
        String part = webPart ? "web part" : "work part";
        String prog = cmd == null || cmd.isEmpty() || cmd.get(0) == null ? "(none)" : cmd.get(0);
        prog = prog.substring(prog.lastIndexOf('/') + 1);
        String what = webPart ? "runs no system command" : "runs only " + WORK_PART_PROGRAMS;
        LOGGER.warning(Character.toUpperCase(part.charAt(0)) + part.substring(1) + ": refused to run " + prog + ": the " + part + " " + what);
        throw new SecurityException("the " + part + " " + what + ": " + prog);
    }

    /**
     * The umask of the programs the panel starts (30/11/2026, the owner's choice "A").
     *
     * <p>The panel's own files are private: its rc.d script starts it with umask 077 however it is started (at boot, by
     * upgrade-panel.sh, from its own page), RcService. What it starts gets 022, as rc gives every service at boot: a
     * service restarted from the panel, an installer, a site's command run now, behave as they would after a restart of
     * the server. Measured on 30/11/2026: the panel restarted by upgrade-panel.sh ran with 077 until the server
     * restarted, at boot with 022, and every child inherited whichever it had; Kafka's installer, run under 077, left
     * Debezium's plugin unreadable by Kafka Connect.
     *
     * <p>How: {@code /bin/sh -c 'umask 022 && unset PWD && exec "$@"' sh <program> <arguments>}. The shell sets the umask
     * and becomes the program (exec: the same process, the same pid), which gets its arguments exactly as given, never
     * parsed by the shell, and the environment exactly as given: sh always sets PWD to the folder it is in (measured on
     * FreeBSD 15.1), so PWD goes away when the environment had none (RunAs gives the command PATH and LANG only), and
     * when it had one, it is put back as it was ({@code export PWD="$0"}, the value an argument, never shell text). Left
     * as they are, with the umask they inherit:
     * <ul>
     * <li>a program that is not there: Java says "Cannot run program", as it always did, instead of a shell's 127;</li>
     * <li>the parts of the panel itself (web part, work part): started with {@link #runPanelPart}, they are the panel;</li>
     * <li>in the work part, which may run no shell (and starts only its few programs, whose files are the panel's);
     *     in the web part nothing starts at all.</li>
     * </ul>
     */
    public static final String CHILD_UMASK = "022";

    /** The shell that sets the umask and becomes the program, for an environment without PWD. */
    static final List<String> UMASK_PREFIX = List.of("/bin/sh", "-c", "umask " + CHILD_UMASK + " && unset PWD && exec \"$@\"", "sh");
    /** The same for an environment with PWD: the value follows it, as the shell's $0. */
    static final String UMASK_KEEPING_PWD = "umask " + CHILD_UMASK + " && export PWD=\"$0\" && exec \"$@\"";

    /**
     * The command a child is started with: the given one behind {@link #UMASK_PREFIX} (or the shell that puts PWD back,
     * when the child's environment has one), the program by its absolute path (found as Java would find it, in the
     * panel's PATH, with the folders {@link #applyPath} adds); unchanged when it is not there, or in a part of the panel
     * that starts no shell.
     */
    static List<String> forChild(List<String> cmd, java.util.Map<String, String> environment) {
        if (webPart || workPart || cmd == null || cmd.isEmpty() || cmd.get(0) == null || cmd.get(0).isEmpty()) return cmd;
        if (cmd.size() > 4 && cmd.get(0).equals("/bin/sh") && cmd.get(1).equals("-c")
                && (cmd.get(2).equals(UMASK_PREFIX.get(2)) || cmd.get(2).equals(UMASK_KEEPING_PWD))) return cmd;   // started again
        String prog = cmd.get(0);
        String absolute = prog.indexOf('/') >= 0 ? prog : resolve(prog);
        if (absolute == null) return cmd;
        java.io.File f = new java.io.File(absolute);
        if (!f.isAbsolute() || !f.isFile() || !f.canExecute()) return cmd;
        String pwd = environment == null ? null : environment.get("PWD");
        List<String> wrapped = new java.util.ArrayList<>(pwd == null ? UMASK_PREFIX : List.of("/bin/sh", "-c", UMASK_KEEPING_PWD, pwd));
        wrapped.add(absolute);
        wrapped.addAll(cmd.subList(1, cmd.size()));
        return wrapped;
    }

    /** The only way the panel starts a process: {@code pb.start()}, refused in the web part, with umask 022 (CHILD_UMASK). */
    public static Process start(ProcessBuilder pb) throws IOException {
        return start(pb, true);
    }

    private static Process start(ProcessBuilder pb, boolean child) throws IOException {
        allowed(pb.command());
        LinkKept.beside(pb);
        if (child) pb.command(forChild(pb.command(), pb.environment()));
        return pb.start();
    }

    /** {@link ProcessBuilder#startPipeline}, refused in the web part, each with umask 022 (CHILD_UMASK). */
    public static List<Process> startPipeline(List<ProcessBuilder> builders) throws IOException {
        for (ProcessBuilder pb : builders) allowed(pb.command());
        for (ProcessBuilder pb : builders) pb.command(forChild(pb.command(), pb.environment()));
        return ProcessBuilder.startPipeline(builders);
    }

    /**
     * Result of a command execution.
     *
     * @param exitCode  exit code of the process, -1 on timeout, -2 on IOException
     * @param output    stdout + stderr combined (always non-null, even if empty)
     * @param timedOut  true if the process was killed for exceeding the timeout
     * @param command   the command executed (useful for logging)
     */
    public record Result(int exitCode, String output, boolean timedOut, List<String> command) {
        /** true if exitCode == 0 AND there was no timeout. */
        public boolean success() { return exitCode == 0 && !timedOut; }

        /** Trimmed output (removes leading/trailing whitespace). */
        public String outputTrim() { return output == null ? "" : output.trim(); }

        /** Human-readable string for logs. */
        @Override
        public String toString() {
            return "Shell.Result{exit=" + exitCode + (timedOut ? ",TIMEOUT" : "")
                + ",cmd=" + command + ",out=" + outputTrim() + "}";
        }
    }

    /**
     * Runs a command with separate arguments (NO shell, no injection).
     *
     * @param timeout maximum execution time; if exceeded the process is killed
     * @param cmd     command + separate arguments, e.g.: {@code "/usr/sbin/service", "fail2ban", "restart"}
     */
    public static Result run(Duration timeout, String... cmd) {
        return runInternal(timeout, Arrays.asList(cmd));
    }

    /**
     * Runs a command with separate arguments, with the default timeout (30s).
     */
    public static Result run(String... cmd) {
        return run(DEFAULT_TIMEOUT, cmd);
    }

    /**
     * Like {@link #run(Duration, String...)}, but with a text on the command's standard input, then
     * EOF. For secrets that a command can read from there (a password for mysql): among the
     * arguments anyone could see them with ps, and a timeout would write them to the log with the command.
     */
    public static Result runWithInput(Duration timeout, String input, String... cmd) {
        return runInternal(timeout, Arrays.asList(cmd), input == null ? "" : input);
    }

    /**
     * Like {@link #run(Duration, String...)}, but the command gets exactly this environment and nothing of the panel's.
     * For a command that starts as root and then becomes another user (chroot -u, env -i): the dynamic linker reads
     * LD_PRELOAD and its kin from the environment while the program is still root (RunAs).
     */
    public static Result runWithEnvironment(Duration timeout, java.util.Map<String, String> environment, String... cmd) {
        return runInternal(timeout, Arrays.asList(cmd), null, environment);
    }

    /** Like {@link #runWithEnvironment}, with this text on the command's input (freebsd-update's answers, JailUpdates). */
    public static Result runWithEnvironmentAndInput(Duration timeout, java.util.Map<String, String> environment, String input, String... cmd) {
        return runInternal(timeout, Arrays.asList(cmd), input == null ? "" : input, environment);
    }

    /**
     * Like {@link #runWithInput}, with these bytes on the command's input, as they are: a crontab read as ISO-8859-1
     * goes back byte for byte, where a text would be written as UTF-8 (CronManagement).
     */
    public static Result runWithBytes(Duration timeout, byte[] input, String... cmd) {
        return runInternal(timeout, Arrays.asList(cmd), input == null ? new byte[0] : input, null, true, true);
    }

    /**
     * Like {@link #run(Duration, String...)}, but the output is the command's standard output only: its errors are
     * dropped. For a mysql query whose lines are rows: an error merged in ("ERROR 2002 ...") would be read as a row.
     */
    public static Result runOutputOnly(Duration timeout, String... cmd) {
        return runInternal(timeout, Arrays.asList(cmd), null, null, true, false);
    }

    /** At most this much of a poured command's output is kept in its Result; every line still goes to the consumer. */
    public static final int POURED_KEPT = 256 * 1024;

    /**
     * A long command whose lines go somewhere as they come (a job's log), with a real time limit: a guard thread stops
     * the command and everything it started when the time is up, so the reading ends too; one that is changing the
     * packages or FreeBSD is waited for instead (endsInTime). Until 18/12/2026 the Kafka
     * upgrade and the move to KRaft read the install script's lines and then waited without any limit, and the package
     * jobs and pkg's branch kept a guard of their own each; a hung download held the package turn for good.
     *
     * @param environment added to the panel's (KAFKA_RESET_DATA), may be empty
     * @param line        each line, without its end, as it comes; may be null
     * @return the exit code (-1 out of time, -2 not started, -3 interrupted), the first {@link #POURED_KEPT} characters
     *         of the output, and whether the time ran out
     */
    public static Result pour(Duration timeout, List<String> cmd, java.util.Map<String, String> environment,
                              java.util.function.Consumer<String> line) {
        LinkKept links = LinkKept.before(cmd);
        Result r;
        String lost;
        try { r = pourNow(timeout, cmd, environment, line); } finally { lost = links.after(); }
        return lost == null ? r : new Result(-2, lost, false, cmd);
    }

    private static Result pourNow(Duration timeout, List<String> cmd, java.util.Map<String, String> environment,
                                  java.util.function.Consumer<String> line) {
        ProcessBuilder pb = new ProcessBuilder(new java.util.ArrayList<>(cmd));
        applyPath(pb);
        if (environment != null) pb.environment().putAll(environment);
        pb.redirectInput(ProcessBuilder.Redirect.from(NO_STDIN));
        pb.redirectErrorStream(true);
        Process p;
        try {
            p = start(pb, true);
        } catch (IOException e) {
            notRun(cmd, e);
            return new Result(-2, "IOException: " + e.getMessage(), false, cmd);
        }
        java.util.concurrent.atomic.AtomicBoolean late = new java.util.concurrent.atomic.AtomicBoolean();
        final String language = org.daemoxcp.web.i18n.I18n.current();
        Thread guard = Thread.ofVirtual().start(() -> {
            try {
                if (!endsInTime(p, timeout, cmd, line, language)) {
                    late.set(true);
                    ProcessStop.forceTree(p);
                }
            } catch (InterruptedException ignored) {
                // the command ended: the guard is no longer needed
            }
        });
        StringBuilder kept = new StringBuilder();
        try (java.io.BufferedReader br = new java.io.BufferedReader(
                new java.io.InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String l;
            while ((l = br.readLine()) != null) {
                if (kept.length() < POURED_KEPT) kept.append(l).append('\n');
                if (line != null) line.accept(l);
            }
        } catch (IOException e) {
            // the command was stopped, or closed its output: the exit code says which
        }
        try {
            int code = p.waitFor();
            guard.interrupt();
            if (late.get()) {
                LOGGER.log(Level.WARNING, "Shell timeout after {0}ms: {1}", new Object[]{timeout.toMillis(), cmd});
                return new Result(-1, kept.toString(), true, cmd);
            }
            return new Result(code, kept.toString(), false, cmd);
        } catch (InterruptedException e) {
            int code = afterInterruption(p, cmd, () -> ProcessStop.forceTree(p));
            guard.interrupt();
            return new Result(code, kept.toString(), false, cmd);
        }
    }

    /** The words of pkg that change what is installed. */
    private static final java.util.Set<String> PKG_CHANGES = java.util.Set.of("upgrade", "install", "delete", "remove", "autoremove", "add");
    /** pkg's own options that take a value, before its command. */
    private static final java.util.Set<String> PKG_OPTIONS_WITH_VALUE = java.util.Set.of("-j", "-c", "-r", "-C", "-R", "-o");
    /** With one of these pkg changes nothing: it only looks, or only downloads. */
    private static final java.util.Set<String> PKG_ONLY_LOOKS = java.util.Set.of("-n", "--dry-run", "-F", "--fetch-only");

    /**
     * Does that command line change the packages or FreeBSD itself? Stopped halfway, such a command leaves the server
     * between two versions, so it is never stopped for being slow (the owner's rule, 23/12/2026: no update stays
     * halfway). Downloading and simulating can be stopped.
     */
    static boolean changesTheSystem(String commandLine) {
        for (String part : commandLine.split("[;&|\n]")) {
            String[] w = part.trim().split("\\s+");
            for (int i = 0; i < w.length; i++) {
                String program = w[i].substring(w[i].lastIndexOf('/') + 1);
                List<String> rest = Arrays.asList(w).subList(i + 1, w.length);
                if (program.equals("freebsd-update")) {
                    if (rest.contains("install") || rest.contains("rollback")) return true;
                    break;
                }
                if (!program.equals("pkg") && !program.equals("pkg-static")) continue;
                int c = 0;
                while (c < rest.size() && rest.get(c).startsWith("-")) c += PKG_OPTIONS_WITH_VALUE.contains(rest.get(c)) ? 2 : 1;
                if (c < rest.size() && PKG_CHANGES.contains(rest.get(c)) && rest.stream().noneMatch(PKG_ONLY_LOOKS::contains)) return true;
                break;
            }
        }
        return false;
    }

    /** Is that process, or one it started (a script's pkg), changing the packages or FreeBSD right now? */
    private static boolean changesTheSystem(Process p) {
        if (webPart || workPart) return false;       // they start none of these
        List<String> pids = java.util.stream.Stream.concat(java.util.stream.Stream.of(p.toHandle()), p.descendants())
                .map(h -> String.valueOf(h.pid())).toList();
        Result r = runInternal(Duration.ofSeconds(10), List.of("/bin/ps", "-ww", "-o", "command=", "-p", String.join(",", pids)));
        return r.output().lines().anyMatch(l -> changesTheSystem(l));
    }

    /** How often a command past its limit is looked at again: once what it installed is done, the limit counts again. */
    static long pastLimitMs = 20_000;

    /**
     * Waits for the end. False when the limit came and the command has to be stopped; one that is changing the packages
     * or FreeBSD is waited for instead, as long as it takes, and the job's log says so.
     */
    private static boolean endsInTime(Process p, Duration timeout, List<String> cmd, java.util.function.Consumer<String> line, String language)
            throws InterruptedException {
        if (p.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) return true;
        boolean said = false;
        while (changesTheSystem(p)) {
            if (!said) {
                said = true;
                String minutes = String.valueOf(Math.max(1, timeout.toMinutes()));
                LOGGER.log(Level.INFO, "Past its {0} minutes, not stopped because it is installing: {1}", new Object[]{minutes, cmd});
                if (line != null) line.accept(org.daemoxcp.web.i18n.I18n.t(language, "server.updateJob.stillInstalling", java.util.Map.of("minutes", minutes)));
            }
            if (p.waitFor(pastLimitMs, TimeUnit.MILLISECONDS)) return true;
        }
        return !p.isAlive();
    }

    /**
     * The thread that waits was told to stop: the command is stopped too (-3), unless it is changing the packages or
     * FreeBSD: then its end is waited for first, and its code given.
     */
    private static int afterInterruption(Process p, List<String> cmd, Runnable stop) {
        try {
            if (p.isAlive() && !changesTheSystem(p)) {
                stop.run();
                return -3;
            }
            LOGGER.log(Level.INFO, "Asked to stop while it is installing: waited for: {0}", cmd);
            while (true) {
                try {
                    return p.waitFor();
                } catch (InterruptedException again) {
                    // asked again: the answer is the same
                }
            }
        } finally {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * A part of the panel itself (its web part, its work part): like {@link #runWithEnvironment} (environment null: the
     * panel's), but with the panel's own umask, 077, not the 022 of the programs it starts (CHILD_UMASK). Only
     * PanelSeparation and WorkPart start one; ChildUmaskTest checks that nothing else does.
     */
    public static Result runPanelPart(Duration timeout, java.util.Map<String, String> environment, String... cmd) {
        return runInternal(timeout, Arrays.asList(cmd), null, environment, false);
    }

    /**
     * Runs a command string via {@code sh -c}.
     * USE ONLY with static commands or already sanitized input -- shell injection risk.
     *
     * @param timeout maximum duration
     * @param shellCommand string that will be passed to {@code sh -c "..."}
     */
    public static Result runShell(Duration timeout, String shellCommand) {
        return runInternal(timeout, List.of("sh", "-c", shellCommand));
    }

    /** Runs via sh -c with the default timeout (30s). */
    public static Result runShell(String shellCommand) {
        return runShell(DEFAULT_TIMEOUT, shellCommand);
    }

    /**
     * Runs a fixed shell script via {@code sh -c}, with the values as its positional parameters: the script reads
     * them as "$1", "$2"... or all of them as "$@" (quoted, always). $0 is "sh". A value is never shell code: a
     * quote, a ";", a "$(...)", a space or a "*" in it stay in the value (MAIL-PARITY.md stage 5, as DaemoxCP Mail's
     * SHELL-VALUES.md).
     *
     * @param timeout maximum duration
     * @param script fixed text: no value is pasted into it
     * @param values the positional parameters; a null one is refused by ProcessBuilder (NullPointerException)
     */
    public static Result runShellWith(Duration timeout, String script, String... values) {
        List<String> cmd = new java.util.ArrayList<>(List.of("sh", "-c", script, "sh"));
        cmd.addAll(java.util.Arrays.asList(values));
        return runInternal(timeout, cmd);
    }

    /**
     * The PATH with which child processes are launched.
     *
     * The panel simply inherited the PATH of whoever had started it. From the command line that is
     * fine; started from rc.d it can be much shorter, and then a command that lives in
     * /usr/local/bin -- mysqldump, mysql, nginx, php-fpm, fail2ban-client --
     * simply "does not exist". The failure shows up far from here, in the form of
     * "mysqldump is not installed", which sends you looking for a package that is there.
     *
     * The standard folders are APPENDED to the inherited ones: that way we do not change
     * which binary wins for the commands that already resolved, and we only add what
     * was missing. The order is that of the FreeBSD default PATH in login.conf.
     */
    private static final String FULL_PATH = buildPath();

    private static String buildPath() {
        String inherited = System.getenv("PATH");
        java.util.LinkedHashSet<String> parts = new java.util.LinkedHashSet<>();
        if (inherited != null)
            for (String d : inherited.split(":")) if (!d.isBlank()) parts.add(d);
        for (String d : new String[]{"/sbin", "/bin", "/usr/sbin", "/usr/bin",
                                     "/usr/local/sbin", "/usr/local/bin"})
            parts.add(d);
        return String.join(":", parts);
    }

    /**
     * Applies the same PATH to a ProcessBuilder built elsewhere.
     *
     * It is needed because not everything goes through here: the long commands that write the log as
     * output arrives, and the MySQL clients that read a password from an option file (MysqlOptionFile), build
     * their own ProcessBuilder. Without this call they inherit the PATH of the
     * panel and may not find programs that are there: it happened with mysqldump,
     * where --print-defaults worked (it went through Shell) and the real dump did not.
     */
    public static void applyPath(ProcessBuilder pb) {
        if (pb == null) return;
        pb.environment().put("PATH", FULL_PATH);
        java.util.List<String> cmd = pb.command();
        if (cmd == null || cmd.isEmpty()) return;
        String prog = cmd.get(0);
        if (prog == null || prog.isEmpty() || prog.indexOf('/') >= 0) return;   // already absolute
        String absolute = resolve(prog);
        if (absolute != null) cmd.set(0, absolute);
    }

    /**
     * The absolute path of a program, searched in the same folders as the complete PATH.
     * Returns null if it exists nowhere: in that case the name stays as it was and
     * the error that follows is the right one, that is, "the program is not there" for real.
     */
    public static String resolve(String prog) {
        if (prog == null || prog.isEmpty() || prog.indexOf('/') >= 0) return prog;
        for (String d : FULL_PATH.split(":")) {
            if (d.isBlank()) continue;
            java.io.File f = new java.io.File(d, prog);
            if (f.isFile() && f.canExecute()) return f.getAbsolutePath();
        }
        return null;
    }

    /** The PATH the panel really uses for subprocesses. */
    public static String fullPath() { return FULL_PATH; }

    /**
     * The standard input of every child: /dev/null, that is, immediate EOF.
     *
     * Without this line ProcessBuilder gives it its default pipe, which the JVM keeps
     * open for writing and never writes to: whoever reads gets neither data nor EOF and stays
     * stuck until the timeout. Measured on the FreeBSD 15.1 VM on 2026-10-23: a `read x`
     * passed to runShell with an 8s timeout returns after 8102 ms, exit -1, timedOut true; the
     * same command with </dev/null returns in 3 ms. In the updater jobs the timeouts
     * are 1800 or 3600 seconds, so that wait is half an hour or an hour in which the
     * package turn stays taken and every other operation is refused.
     *
     * Nobody can answer that prompt: the child does not inherit the terminal, it gets
     * its own pipe, and what the operator types goes to the PANEL's stdin. So
     * the wait is not a wait, it is a hang.
     *
     * EOF is not an error: a command that reads without checking the result of the read
     * carries on with an empty value instead of stopping. This removes the wait, it does not
     * turn a prompt into an error -- whoever adds a command that asks for something must
     * check the result of the read.
     */
    private static final java.io.File NO_STDIN = new java.io.File("/dev/null");

    private static Result runInternal(Duration timeout, List<String> cmd) {
        return runInternal(timeout, cmd, null, null);
    }

    private static Result runInternal(Duration timeout, List<String> cmd, String input) {
        return runInternal(timeout, cmd, input, null);
    }

    private static Result runInternal(Duration timeout, List<String> cmd, String input, java.util.Map<String, String> environment) {
        return runInternal(timeout, cmd, input, environment, true);
    }

    private static Result runInternal(Duration timeout, List<String> cmd, String input, java.util.Map<String, String> environment, boolean child) {
        return runInternal(timeout, cmd, input == null ? null : FileText.bytes(input), environment, child, true);
    }

    /**
     * input null: the standard input is /dev/null (see NO_STDIN); otherwise those bytes, then EOF. child false: a part
     * of the panel, with its umask (runPanelPart). errors false: the standard error dropped (runOutputOnly).
     */
    private static Result runInternal(Duration timeout, List<String> cmd, byte[] input, java.util.Map<String, String> environment,
                                      boolean child, boolean errors) {
        LinkKept links = LinkKept.before(cmd);
        Result r;
        String lost;
        try { r = runNow(timeout, cmd, input, environment, child, errors); } finally { lost = links.after(); }
        return lost == null ? r : new Result(-2, lost, false, cmd);
    }

    private static Result runNow(Duration timeout, List<String> cmd, byte[] input, java.util.Map<String, String> environment,
                                 boolean child, boolean errors) {
        // applyPath and not just the PATH in the environment: Java looks for the program to launch with the
        // panel's PATH, not with the child's. Started from rc.d without /usr/local, the panel
        // did not find nginx, mysql... even though the child's PATH had them: DaemoxCP Mail met it on its
        // production server on 2026-11-07, three first-boot migrations stuck on "Cannot run program nginx".
        ProcessBuilder pb = new ProcessBuilder(new java.util.ArrayList<>(cmd));
        applyPath(pb);
        if (environment != null) {
            pb.environment().clear();
            pb.environment().putAll(environment);
        }
        pb.redirectInput(input == null ? ProcessBuilder.Redirect.from(NO_STDIN) : ProcessBuilder.Redirect.PIPE);
        if (errors) pb.redirectErrorStream(true);
        else pb.redirectError(ProcessBuilder.Redirect.DISCARD);
        Process p = null;
        try {
            p = start(pb, child);
            if (input != null) {
                // Written by a thread of its own: a child that does not read leaves a write bigger than the pipe's
                // buffer waiting, and here the wait below, with its limit, would never come (a crontab can be 64 KB).
                // A child that exits without reading closes the pipe: that is not the writer's error.
                final Process child0 = p;
                Thread.ofVirtual().start(() -> {
                    try (java.io.OutputStream in = child0.getOutputStream()) {
                        in.write(input);
                    } catch (IOException closedByChild) {
                        // the outcome is given by the exit code
                    }
                });
            }
            // Critical FIX: the kernel pipe buffer is typically 64KB.
            // If we do NOT read stdout in parallel, processes that produce >64KB
            // of output (e.g. pfctl -T show on 100k+ entries) block and waitFor()
            // waits until the timeout. We solve it by reading stdout in a separate thread.
            final Process pFinal = p;
            final java.io.ByteArrayOutputStream said = new java.io.ByteArrayOutputStream();
            java.util.concurrent.CompletableFuture<Void> outputFuture =
                java.util.concurrent.CompletableFuture.runAsync(() -> readOutput(pFinal, said),
                    java.util.concurrent.CompletableFuture.delayedExecutor(0,
                        TimeUnit.MILLISECONDS,
                        java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()));

            if (!endsInTime(p, timeout, cmd, null, "en")) {
                ProcessStop.force(p);
                // Wait a moment for the kill to reach its target
                p.waitFor(2, TimeUnit.SECONDS);
                try { outputFuture.get(2, TimeUnit.SECONDS); } catch (Exception ignored) {}
                LOGGER.log(Level.WARNING, "Shell timeout after {0}ms: {1}",
                    new Object[]{timeout.toMillis(), cmd});
                return new Result(-1, said.toString(StandardCharsets.UTF_8), true, cmd);
            }
            // Process finished -- fetch the output (already read in parallel)
            // A service it started may keep the output open: what the program wrote is there all the same. Until
            // 30/12/2026 the whole of it was lost then, and the answer was "done" with nothing said.
            try { outputFuture.get(5, TimeUnit.SECONDS); } catch (Exception ignored) {}
            return new Result(p.exitValue(), said.toString(StandardCharsets.UTF_8), false, cmd);
        } catch (IOException e) {
            notRun(cmd, e);
            return new Result(-2, "IOException: " + e.getMessage(), false, cmd);
        } catch (InterruptedException e) {
            final Process started = p;
            return new Result(started == null ? -3 : afterInterruption(started, cmd, () -> ProcessStop.force(started)), "Interrupted: " + e.getMessage(), false, cmd);
        }
    }

    /** A program that is not there is a state of the server (its administrator took the package away): a note, not a fault. */
    private static void notRun(List<String> cmd, IOException e) {
        if (String.valueOf(e.getMessage()).matches("(?s).*\\berror[=:] ?2\\b.*")) LOGGER.info("Shell: not on this server: " + cmd.get(0));
        else LOGGER.log(Level.WARNING, "Shell IOException: " + cmd, e);
    }

    private static void readOutput(Process p, java.io.ByteArrayOutputStream said) {
        try {
            p.getInputStream().transferTo(said);
        } catch (IOException e) {
            // the program was stopped: what had come is there
        }
    }
}
