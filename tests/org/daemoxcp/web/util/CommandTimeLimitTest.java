package org.daemoxcp.web.util;

import org.daemoxcp.web.handlers.kafka.KafkaJob;
import org.daemoxcp.web.i18n.I18n;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Every command the panel runs has a time limit, or a reason written here why it has none (MAIL-PARITY.md stage 4, as
 * DaemoxCP Mail's CommandTimeLimitTest of 15/12/2026).
 *
 * <p>Until 18/12/2026 about forty places built their own process. Seventeen waited for it with waitFor() and no limit:
 * the System page's job commands (an install, MySQL stopping, a copy), which did not even read the output (a command
 * that wrote more than a pipe holds stopped for good) and gave the command an input that was never closed (a command
 * that asked something waited forever, and the package turn with it); the Kafka upgrade and the move to KRaft, which
 * read the install script to its end; mysqldump, for an export and for the copy taken before a database is deleted;
 * the services page's script; MySQL's restart from its configuration page. Eight more read the output to its end and
 * only then waited with a limit, which therefore never came: the rc.d script's checks, the product rename, the
 * crontab, MySQL's TLS status, the panel's certificate. Now they go through Shell, the long jobs through Shell.pour,
 * which stops the command and what it started at the limit; the rest is listed here with its reason.
 *
 * <p>It runs on the VM, as root, from the project root (MySQL running, for mysqldump's part):
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.util.CommandTimeLimitTest
 */
public class CommandTimeLimitTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    /** A command that writes a line, then hangs: through sh, so the sleep is a child of the shell. */
    static final String HANGS = "echo started; sleep 30; echo late";

    /** Fast enough to tell a limit of one second from a command left to its 30 seconds. */
    static final long QUICK_MS = 8000;

    /**
     * The waits without a limit that stay, each with its reason: file, a piece of its line, why. A new one fails the
     * test until it gets a limit or a line here.
     */
    static final String[][] ALLOWED = {
        {"ServerSetup.java", "exit = p.waitFor()", "a script of the installation started from the terminal menu: pkg can take"
                + " long, its output goes to the log as it comes, a limit would cut it"},
        {"MysqlBackup.java", "int output = p.waitFor()", "a guard thread stops mysqldump at its limit"},
        {"SqlImportStart.java", "int exitCode = job.process.waitFor()", "an SQL import: hours for a big database,"
                + " stopped from its page (SqlImportCancel)"},
    };

    /** Output read inline before a timed wait, each with its reason: file, a piece of the process's line, why. */
    static final String[][] READ_ALLOWED = {};

    /**
     * Every process still built by hand, outside Shell, each with its reason: file, a piece of its first two lines,
     * why. A new one fails the test until it goes through Shell or gets a line here.
     */
    static final String[][] HAND_BUILT = {
        {"ServerSetup.java", "new ProcessBuilder(\"/bin/sh\", scripts.resolve(name)", "an installation script: minutes of output in the log as it comes, no"
                + " limit on purpose, secrets in its environment"},
        {"ProcessStop.java", "new ProcessBuilder(\"/bin/kill\"", "kill(1), which ends by itself: Shell stops its own commands through here"},
        {"AcmeSh.java", "new ProcessBuilder(new ArrayList<>(cmd))", "acme.sh with RunAs's environment only, its output"
                + " capped, its whole process tree stopped"},
        {"CronManagement.java", "new ProcessBuilder(command).redirectErrorStream(true).directory(", "a site's cron job"
                + " run now: its output streamed to the page, stopped at its maximum time with what it started (CronRuns)"},
        {"MysqlBackup.java", "new ProcessBuilder(cmd)", "mysqldump streamed into the file line by line, its DEFINERs"
                + " taken out, its errors read apart, a guard thread stops it"},
        {"SiteFiles.java", "new ProcessBuilder(argv)", "a site's command with an emptied environment, bytes on its"
                + " input, its output into a file or capped in memory, a timed wait"},
        {"SqlImportStart.java", "new ProcessBuilder(org.daemoxcp.web.system.MysqlClient.pv(cleaned))", "pv into mysql,"
                + " a pipeline of two: pv's percentages on its error stream, the import stopped from its page"},
        {"SqlImportStart.java", "new ProcessBuilder(org.daemoxcp.web.system.MysqlClient.importInto(options.option()",
                "the second half of pv's pipeline: the import, stopped from its page"},
        {"PanelUpdate.java", "new ProcessBuilder(cmd)", "daemon(8) detaches the panel's update program, which stops and"
                + " starts the panel: its output into its own log, its environment set, daemon waited for 20 seconds"},
        {"JavaUpdate.java", "new ProcessBuilder(cmd)", "daemon(8) detaches the program that updates the panel's Java with"
                + " the panel stopped: its output into the job's log, daemon waited for 20 seconds"},
    };

    /** The two imports without pv, the same line twice: file, piece, why, how many. */
    static final String[][] HAND_BUILT_TWICE = {
        {"SqlImportStart.java", "job.process = org.daemoxcp.web.util.Shell.start(new ProcessBuilder(", "an SQL import"
                + " reading its file (with or without DELIMITER): hours for a big database, stopped from its page", "2"},
    };

    /**
     * Is the output of the process started at line i read inline (not by a thread or a future) before a timed wait
     * made outside a thread? A block opened on a line with "->", a Thread or a future runs in another thread.
     */
    static boolean readsBeforeWait(String[] lines, int i) {
        java.util.ArrayDeque<Boolean> blocks = new java.util.ArrayDeque<>(); // true: the block runs in another thread
        boolean read = false;
        for (int j = i; j < Math.min(lines.length, i + 40); j++) {
            String l = lines[j].replaceAll("\"(\\\\.|[^\"\\\\])*\"", "\"\"").replaceAll("'(\\\\.|[^'\\\\])'", "' '")
                    .replaceAll("//.*", "");
            boolean async = l.contains("->") || l.contains("new Thread(") || l.contains("Thread.ofVirtual")
                    || l.contains("supplyAsync") || l.contains("FutureTask");
            boolean inThread = async || blocks.contains(Boolean.TRUE);
            if (!inThread && (l.contains("readAllBytes()") || l.contains("readLine()") || l.contains("readNBytes(")
                    || l.contains("transferTo(") || l.contains(".lines()"))) read = true;
            if (!inThread && l.matches(".*\\.waitFor\\(\\s*[^)\\s].*")) return read;
            for (char c : l.toCharArray()) {
                if (c == '{') blocks.push(async);
                else if (c == '}' && !blocks.isEmpty()) blocks.pop();
            }
        }
        return false;
    }

    /** What a call returned and how long it took; never more than 45 seconds, so the test itself cannot hang. */
    record Took<T>(T value, long ms, String error) {}

    static <T> Took<T> took(Callable<T> call) {
        FutureTask<T> f = new FutureTask<>(call);
        Thread t = Thread.ofVirtual().start(f);
        long t0 = System.nanoTime();
        try {
            T v = f.get(45, TimeUnit.SECONDS);
            return new Took<>(v, (System.nanoTime() - t0) / 1_000_000, null);
        } catch (java.util.concurrent.TimeoutException e) {
            t.interrupt();
            return new Took<>(null, 45_000, "still running after 45 s");
        } catch (Exception e) {
            // ExecutionException, then Method.invoke's InvocationTargetException: the method's own exception inside
            Throwable c = e;
            while ((c instanceof java.util.concurrent.ExecutionException || c instanceof java.lang.reflect.InvocationTargetException)
                    && c.getCause() != null) c = c.getCause();
            return new Took<>(null, (System.nanoTime() - t0) / 1_000_000, c.toString());
        }
    }

    static Object staticField(String className, String name) throws Exception {
        Field f = Class.forName(className).getDeclaredField(name);
        f.setAccessible(true);
        return f.get(null);
    }

    static void setStatic(String className, String name, Object value) throws Exception {
        Field f = Class.forName(className).getDeclaredField(name);
        f.setAccessible(true);
        f.set(null, value);
    }

    /** No values for a script that takes them ("$1"...: MAIL-PARITY.md stage 5). */
    static final String[] NONE = new String[0];

    static Method method(String className, String name, Class<?>... types) throws Exception {
        Method m = Class.forName(className).getDeclaredMethod(name, types);
        m.setAccessible(true);
        return m;
    }

    static String log(KafkaJob job) {
        synchronized (job) { return job.consoleLog.toString(); }
    }

    /** What installs, updates or removes is waited for past its limit; what only looks or downloads is stopped (23/12/2026). */
    static void slowInstallations() throws Exception {
        System.out.println("\n== 2b. A pkg or a freebsd-update that installs is never stopped for being slow ==");
        Method changes = Shell.class.getDeclaredMethod("changesTheSystem", String.class);
        changes.setAccessible(true);
        for (String c : List.of("pkg upgrade -y -U", "/usr/local/sbin/pkg upgrade -y -U nginx", "sh -c pkg upgrade -y -U 2>&1", "/usr/sbin/pkg -j daemoxcp_php85 upgrade -y",
                "pkg-static install -f -y kafka", "pkg -o PKG_DBDIR=/x delete -y a", "/bin/sh /usr/sbin/freebsd-update -f /var/db/x.conf install",
                "/bin/sh /usr/sbin/freebsd-update -j daemoxcp_php85 install", "freebsd-update fetch && freebsd-update install", "pkg update && pkg autoremove -y"))
            check("waited for: " + c, Boolean.TRUE.equals(changes.invoke(null, c)));
        for (String c : List.of("pkg upgrade -F -y -U 2>&1", "pkg upgrade -n -U", "pkg -j daemoxcp_php85 upgrade -n -U", "pkg install --dry-run nginx", "pkg update", "pkg query %n",
                "/bin/sh /usr/sbin/freebsd-update --not-running-from-cron fetch", "sleep 30", "grep upgrade /var/log/pkg.log", "pkg info install"))
            check("stopped at its limit: " + c, Boolean.FALSE.equals(changes.invoke(null, c)));

        Path dir = Files.createTempDirectory(Path.of("/var/tmp"), "ctl-pkg", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Object savedPast = staticField(Shell.class.getName(), "pastLimitMs");
        setStatic(Shell.class.getName(), "pastLimitMs", 300L);
        try {
            // A pkg of the test's own, slow: three seconds, then its last line.
            String pkg = dir.resolve("pkg").toString();
            Files.writeString(Path.of(pkg), "#!/bin/sh\necho begins\nsleep 3\necho installed\nexit 0\n");
            Files.setPosixFilePermissions(Path.of(pkg), PosixFilePermissions.fromString("rwx------"));
            List<String> lines = new java.util.concurrent.CopyOnWriteArrayList<>();
            Took<Shell.Result> t = took(() -> Shell.pour(Duration.ofSeconds(1), List.of("sh", "-c", "\"$1\" upgrade -y -U 2>&1", "sh", pkg), Map.of(), lines::add));
            check("a slow upgrade in a job's log: waited for to its end (" + t.ms() + " ms), its own code, not out of time", t.value() != null
                    && t.ms() >= 2500 && t.value().exitCode() == 0 && !t.value().timedOut() && lines.contains("installed"));
            check("  and the log says so, once", lines.stream().filter(l -> l.contains("still installing")).count() == 1);
            t = took(() -> Shell.runShellWith(Duration.ofSeconds(1), "\"$1\" install -y x", pkg));
            check("a slow installation read whole (runShellWith): the same (" + t.ms() + " ms)", t.value() != null && t.ms() >= 2500
                    && t.value().exitCode() == 0 && t.value().output().contains("installed"));
            t = took(() -> Shell.pour(Duration.ofSeconds(1), List.of("sh", "-c", "\"$1\" upgrade -F -y -U 2>&1", "sh", pkg), Map.of(), null));
            check("a slow download: stopped at its limit (" + t.ms() + " ms)", t.value() != null && t.ms() < 2500 && t.value().timedOut() && t.value().exitCode() == -1);
            t = took(() -> Shell.pour(Duration.ofSeconds(1), List.of("sh", "-c", "\"$1\" install -y x; sleep 30", "sh", pkg), Map.of(), lines::add));
            check("a script that hangs after its pkg has ended: stopped then (" + t.ms() + " ms)", t.value() != null && t.ms() >= 2500 && t.ms() < 12000 && t.value().timedOut());
            for (boolean poured : new boolean[] {true, false}) {
                Shell.Result[] got = new Shell.Result[1];
                boolean[] flagged = new boolean[1];
                Thread waits = new Thread(() -> {
                    got[0] = poured ? Shell.pour(Duration.ofSeconds(60), List.of("sh", "-c", "\"$1\" upgrade -y", "sh", pkg), Map.of(), null)
                            : Shell.runShellWith(Duration.ofSeconds(60), "\"$1\" upgrade -y", pkg);
                    flagged[0] = Thread.currentThread().isInterrupted();
                });
                waits.start();
                Thread.sleep(1000);
                waits.interrupt();
                waits.join(20_000);
                check("its thread told to stop (" + (poured ? "pour" : "run") + "): the pkg ends first, its code given, and the thread knows it was told",
                        got[0] != null && got[0].exitCode() == 0 && flagged[0]);
            }
        } finally {
            setStatic(Shell.class.getName(), "pastLimitMs", savedPast);
            try (Stream<Path> f = Files.walk(dir)) { for (Path x : f.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(x); }
        }
    }

    public static void main(String[] args) throws Exception {
        org.daemoxcp.web.i18n.I18n.setProcessLanguage("en");
        System.out.println("== 1. Shell.pour: the lines as they come, a real limit, what the command started stopped too ==");
        List<String> lines = new java.util.concurrent.CopyOnWriteArrayList<>();
        Took<Shell.Result> t = took(() -> Shell.pour(Duration.ofSeconds(1), List.of("sh", "-c", HANGS), Map.of(), lines::add));
        check("a command that hangs: stopped at its limit with the sleep it started (" + t.ms() + " ms), out of time, -1",
                t.value() != null && t.ms() < QUICK_MS && t.value().timedOut() && t.value().exitCode() == -1);
        check("  its line came while it ran, and is kept", lines.contains("started")
                && t.value() != null && t.value().output().contains("started") && !lines.contains("late"));
        lines.clear();
        t = took(() -> Shell.pour(Duration.ofSeconds(20), List.of("sh", "-c", "echo one; echo two >&2; echo \"value=$DAEMOXCP_TEST_VALUE\"; exit 3"),
                Map.of("DAEMOXCP_TEST_VALUE", "v"), lines::add));
        check("a command that ends: its exit code (3), its lines in order, errors included, the environment added",
                t.value() != null && !t.value().timedOut() && t.value().exitCode() == 3
                        && List.of("one", "two", "value=v").equals(lines) && t.value().output().equals("one\ntwo\nvalue=v\n"));
        t = took(() -> Shell.pour(Duration.ofSeconds(20), List.of("sh", "-c", "read x; echo \"read=$?\""), Map.of(), null));
        check("its input is /dev/null: a command that asks gets an end of file at once (" + t.ms() + " ms), not a wait",
                t.value() != null && t.ms() < QUICK_MS && t.value().output().startsWith("read=") && !t.value().output().equals("read=0\n"));
        int[] count = {0};
        t = took(() -> Shell.pour(Duration.ofSeconds(30), List.of("sh", "-c", "i=0; while [ $i -lt 20000 ]; do echo 0123456789012345678901234567890123456789; i=$((i+1)); done"),
                Map.of(), l -> count[0]++));
        check("a long output: every line to the consumer (" + count[0] + "), only the first " + Shell.POURED_KEPT + " characters kept",
                t.value() != null && count[0] == 20000 && t.value().output().length() <= Shell.POURED_KEPT + 64
                        && t.value().output().length() >= Shell.POURED_KEPT);
        t = took(() -> Shell.pour(Duration.ofSeconds(5), List.of("/nonexistent/daemoxcp-no-program"), Map.of(), null));
        check("a program that is not there: -2, not an exception", t.value() != null && t.value().exitCode() == -2 && !t.value().timedOut());

        System.out.println("\n== 2. Shell's other new ways: the output only, bytes on the input, an input nobody reads ==");
        Took<Shell.Result> o = took(() -> Shell.runOutputOnly(Duration.ofSeconds(10), "sh", "-c", "echo row; echo 'ERROR 2002 (HY000)' >&2"));
        check("runOutputOnly: the rows, not the error line", o.value() != null && o.value().success() && o.value().output().equals("row\n"));
        o = took(() -> Shell.runWithBytes(Duration.ofSeconds(10), new byte[] {'a', (byte) 0xE9, '\n'}, "od", "-An", "-tx1"));
        check("runWithBytes: the bytes as they are (0xE9 stays one byte, not UTF-8's two): "
                        + (o.value() == null ? o.error() : o.value().outputTrim()),
                o.value() != null && o.value().success() && o.value().outputTrim().replaceAll("\\s+", " ").equals("61 e9 0a"));
        byte[] twoMegabytes = new byte[2 * 1024 * 1024];
        o = took(() -> Shell.runWithBytes(Duration.ofSeconds(1), twoMegabytes, "sh", "-c", "sleep 30"));
        check("two megabytes on the input of a command that never reads them: stopped at its limit (" + o.ms() + " ms)",
                o.value() != null && o.ms() < QUICK_MS && o.value().timedOut());
        o = took(() -> Shell.runWithInput(Duration.ofSeconds(10), "\u00e8\n", "od", "-An", "-tx1"));
        check("runWithInput still writes its text as UTF-8", o.value() != null && o.value().outputTrim().replaceAll("\\s+", " ").equals("c3 a8 0a"));

        slowInstallations();

        System.out.println("\n== 3. The panel's commands stop at their limit ==");
        String sysApi = "org.daemoxcp.web.handlers.system.SystemApi";
        Object savedJob = staticField(sysApi, "jobCommandLimit");
        setStatic(sysApi, "jobCommandLimit", Duration.ofSeconds(1));
        try {
            Method outLimited = method(sysApi, "out", String.class, String[].class);
            Method runLimited = method(sysApi, "run", String.class, String[].class);
            Took<Object> a = took(() -> outLimited.invoke(null, HANGS, NONE));
            check("SystemApi.out of a job's command that hangs: stopped at the jobs' limit (" + a.ms() + " ms)",
                    a.error() == null && a.ms() < QUICK_MS && !String.valueOf(a.value()).contains("late"));
            a = took(() -> runLimited.invoke(null, "sleep 30", NONE));
            check("SystemApi.run of the same: false, stopped (" + a.ms() + " ms)", Boolean.FALSE.equals(a.value()) && a.ms() < QUICK_MS);
        } finally {
            setStatic(sysApi, "jobCommandLimit", savedJob);
        }
        check("the jobs' limit is an hour, the slow reads' stays theirs", Duration.ofHours(1).equals(savedJob));
        // With the jobs' own limit: until 18/12/2026 run() never read the output, and its input was a pipe never closed.
        Method out = method(sysApi, "out", String.class, String[].class);
        Method run = method(sysApi, "run", String.class, String[].class);
        Took<Object> big = took(() -> run.invoke(null, "dd if=/dev/zero bs=1k count=1024 2>/dev/null", NONE));
        check("SystemApi.run of a command that writes more than a pipe holds (1 MB): true, its output read (" + big.ms() + " ms)",
                Boolean.TRUE.equals(big.value()) && big.ms() < QUICK_MS);
        big = took(() -> out.invoke(null, "dd if=/dev/zero bs=1k count=1024 2>/dev/null | tr '\\0' x; echo; echo done", NONE));
        check("SystemApi.out of the same: all of it (" + big.ms() + " ms)",
                String.valueOf(big.value()).endsWith("\ndone") && String.valueOf(big.value()).length() > 1024 * 1024);
        big = took(() -> out.invoke(null, "read x; echo \"read=$?\"", NONE));
        check("SystemApi.out of a command that asks: an end of file at once, not a wait (" + big.ms() + " ms)",
                big.ms() < QUICK_MS && String.valueOf(big.value()).startsWith("read=") && !"read=0".equals(big.value()));
        big = took(() -> run.invoke(null, "read x", NONE));
        check("SystemApi.run of a command that asks: false at once, not a wait (" + big.ms() + " ms)",
                Boolean.FALSE.equals(big.value()) && big.ms() < QUICK_MS);
        big = took(() -> out.invoke(null, "echo fine", NONE));
        check("  and a command that ends gives its output", "fine".equals(big.value()));

        KafkaJob job = new KafkaJob("t1", "test", "test");
        Method runInLog = method("org.daemoxcp.web.handlers.system.SystemPackages", "runInLog", KafkaJob.class, String.class, int.class,
                String[].class);
        Took<Object> r = took(() -> runInLog.invoke(null, job, HANGS, 1, NONE));
        String timeOut = I18n.tr("server.w.runInLog.1", Map.of("seconds", "1"));
        check("a package job's command that hangs: stopped with what it started (" + r.ms() + " ms), -1, said in the log",
                Integer.valueOf(-1).equals(r.value()) && r.ms() < QUICK_MS && log(job).contains("  started") && log(job).contains(timeOut));

        Method pkgRun = method("org.daemoxcp.web.system.PkgBranch", "run",
                Class.forName("org.daemoxcp.web.system.PkgBranch$LineLog"), int.class, String[].class);
        r = took(() -> pkgRun.invoke(null, null, 1, new String[] {"sh", "-c", HANGS}));
        check("pkg's branch: a pkg that hangs stopped with what it started (" + r.ms() + " ms), -1, its line kept",
                r.value() != null && r.ms() < QUICK_MS && String.valueOf(r.value()).contains("exitCode=-1") && String.valueOf(r.value()).contains("started"));

        Method plan = method("org.daemoxcp.web.system.PackagePlan", "run", String.class, int.class, String[].class);
        r = took(() -> plan.invoke(null, HANGS, 1, NONE));
        check("pkg's plan: stopped at its limit (" + r.ms() + " ms), -1", r.value() != null && r.ms() < QUICK_MS
                && String.valueOf(r.value()).contains("exitCode=-1"));

        Method rcSh = method("org.daemoxcp.web.system.RcService", "sh", String.class, int.class, String[].class);
        Method rcOk = method("org.daemoxcp.web.system.RcService", "ok", String.class, int.class, String[].class);
        r = took(() -> rcSh.invoke(null, HANGS, 1, NONE));
        check("the rc.d script's sh: stopped at its limit (" + r.ms() + " ms), not read to its end first", r.error() == null && r.ms() < QUICK_MS);
        r = took(() -> rcOk.invoke(null, "sleep 30", 1, NONE));
        check("the rc.d script's ok: false, stopped (" + r.ms() + " ms)", Boolean.FALSE.equals(r.value()) && r.ms() < QUICK_MS);
        r = took(() -> rcSh.invoke(null, "echo out; echo err >&2; exit 4", 10, NONE));
        check("  what it wrote, errors included, whatever its exit code", "out\nerr\n".equals(r.value()));

        String rename = "org.daemoxcp.web.system.ProductRename";
        Object savedRename = staticField(rename, "commandLimit");
        setStatic(rename, "commandLimit", Duration.ofSeconds(1));
        try {
            Method sh = method(rename, "sh", String.class, String[].class);
            r = took(() -> sh.invoke(null, HANGS, NONE));
            check("the rename's commands: null, stopped at their limit (" + r.ms() + " ms)", r.error() == null && r.value() == null && r.ms() < QUICK_MS);
            r = took(() -> sh.invoke(null, "echo kept", NONE));
            check("  and one that ends gives its output", "kept\n".equals(r.value()));
        } finally {
            setStatic(rename, "commandLimit", savedRename);
        }

        Method cron = method("org.daemoxcp.web.system.CronManagement$RealOs", "run", List.class, String.class, int.class);
        r = took(() -> cron.invoke(null, List.of("sh", "-c", HANGS), null, 1));
        check("crontab's commands: \"did not answer\", stopped at their limit (" + r.ms() + " ms)",
                r.ms() < QUICK_MS && String.valueOf(r.error()).contains("did not answer"));
        r = took(() -> cron.invoke(null, List.of("od", "-An", "-tx1"), "a\u00e9\n", 10));
        check("  the crontab's text goes as ISO-8859-1 bytes, as it was read: " + r.value(),
                r.value() != null && String.valueOf(r.value()).replaceAll("\\s+", " ").equals("61 e9 0a"));
        r = took(() -> cron.invoke(null, List.of("sh", "-c", "echo refused >&2; exit 1"), null, 10));
        check("  a refusal: its words", String.valueOf(r.error()).contains("refused"));

        String upgrade = "org.daemoxcp.web.handlers.kafka.KafkaUpgrade";
        Object savedPoured = staticField(upgrade, "pouredLimit");
        setStatic(upgrade, "pouredLimit", Duration.ofSeconds(1));
        String migration = "org.daemoxcp.web.handlers.kafka.KafkaMigration";
        Object savedInstall = staticField(migration, "install");
        try {
            KafkaJob up = new KafkaJob("t2", "test", "test");
            Method poured = method(upgrade, "poured", KafkaJob.class, List.class, Map.class, String.class);
            r = took(() -> poured.invoke(null, up, List.of("sh", "-c", "echo \"value=$DAEMOXCP_TEST_VALUE\"; sleep 30"),
                    Map.of("DAEMOXCP_TEST_VALUE", "v"), "  "));
            check("the Kafka upgrade's pkg and script: stopped with what they started (" + r.ms() + " ms), -1, said in the log",
                    Integer.valueOf(-1).equals(r.value()) && r.ms() < QUICK_MS && log(up).contains("  value=v") && log(up).contains(timeOut));

            KafkaJob move = new KafkaJob("t3", "test", "test");
            setStatic(migration, "install", List.of("/bin/sh", "-c", "echo '[5/9] step'; sleep 30"));
            Method moveJob = method(migration, "runMigrationJob", KafkaJob.class);
            r = took(() -> moveJob.invoke(null, move));
            check("the move to KRaft's script: stopped (" + r.ms() + " ms), the job in error, its step and the time out in the log",
                    r.ms() < QUICK_MS && "error".equals(move.status) && log(move).contains("[5/9] step") && log(move).contains(timeOut)
                            && move.currentStep == 3);
        } finally {
            setStatic(upgrade, "pouredLimit", savedPoured);
            setStatic(migration, "install", savedInstall);
        }
        check("the Kafka jobs' limit is an hour", Duration.ofHours(1).equals(savedPoured));

        Path dir = Files.createTempDirectory(Path.of("/var/tmp"), "ctl-test",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        try {
            Path script = dir.resolve("service_manager.sh");
            Files.writeString(script, "echo started\nsleep 30\necho late\n");
            String action = "org.daemoxcp.web.handlers.services.ServiceAction";
            Object savedScript = staticField(action, "scriptLimit");
            setStatic(action, "scriptLimit", Duration.ofSeconds(1));
            try {
                Method exec = method(action, "executeScript", String.class, String.class, String.class);
                r = took(() -> exec.invoke(null, script.toString(), "nginx", "status"));
                check("the services page's script: \"failed\", stopped at its limit (" + r.ms() + " ms)", "failed".equals(r.value()) && r.ms() < QUICK_MS);
                Files.writeString(script, "echo one\necho completed\n");
                r = took(() -> exec.invoke(null, script.toString(), "nginx", "status"));
                check("  and a script that ends: its lines on one line, as before", "onecompleted".equals(r.value()));
            } finally {
                setStatic(action, "scriptLimit", savedScript);
            }
            check("the services' limit is ten minutes", Duration.ofMinutes(10).equals(savedScript));

            Path dump = dir.resolve("mysqldump");
            // exec: the sleep is the process the guard stops, as mysqldump is one process of its own
            Files.writeString(dump, "#!/bin/sh\necho '-- started'\nexec sleep 30\n");
            Files.setPosixFilePermissions(dump, PosixFilePermissions.fromString("rwx------"));
            String backup = "org.daemoxcp.web.system.MysqlBackup";
            Object savedProgram = staticField(backup, "program");
            Object savedLimit = staticField(backup, "limit");
            setStatic(backup, "program", dump.toString());
            setStatic(backup, "limit", Duration.ofSeconds(1));
            try {
                Method export = method(backup, "export", String.class, String.class, Path.class,
                        java.util.function.Consumer.class, java.util.function.Consumer.class);
                Path file = dir.resolve("out").resolve("dump.sql");
                r = took(() -> export.invoke(null, "daemoxcp_test", "", file, null, null));
                boolean noMysql = String.valueOf(r.error()).contains("socket") || String.valueOf(r.error()).contains("Connection refused");
                if (noMysql) System.out.println("    (MySQL's socket is not there: mysqldump's part needs MySQL running) " + r.error());
                check("mysqldump that hangs: stopped by its guard (" + r.ms() + " ms), \"did not end\"",
                        r.ms() < QUICK_MS && String.valueOf(r.error()).contains("did not end"));
            } finally {
                setStatic(backup, "program", savedProgram);
                setStatic(backup, "limit", savedLimit);
            }
            check("mysqldump's limit is six hours, its program MysqlClient's mysqldump", Duration.ofHours(6).equals(savedLimit)
                    && staticField("org.daemoxcp.web.system.MysqlClient", "MYSQLDUMP").equals(savedProgram));
        } finally {
            try (Stream<Path> s = Files.walk(dir)) {
                for (Path p : s.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
            }
        }

        System.out.println("\n== 4. The waits without a limit in the sources ==");
        List<String> unknown = new ArrayList<>();
        Map<String, Integer> used = new LinkedHashMap<>();
        for (String[] a : ALLOWED) used.put(a[0] + " " + a[1], 0);
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            for (Path p : files.filter(x -> x.toString().endsWith(".java")).sorted().toList()) {
                if (p.getFileName().toString().equals("Shell.java")) continue;
                String[] src = Files.readString(p).split("\n", -1);
                for (int i = 0; i < src.length; i++) {
                    String code = src[i].replaceAll("//.*", "");
                    if (!code.contains(".waitFor()")) continue;
                    String at = p.getFileName() + ":" + (i + 1);
                    String why = null;
                    for (String[] a : ALLOWED)
                        if (a[0].equals(p.getFileName().toString()) && code.contains(a[1])) {
                            why = a[2];
                            used.merge(a[0] + " " + a[1], 1, Integer::sum);
                        }
                    System.out.println("    " + (why == null ? "NO LIMIT, NO REASON  " : "allowed  ") + at
                            + (why == null ? "  " + code.trim() : "  (" + why + ")"));
                    if (why == null) unknown.add(at + " " + code.trim());
                }
            }
        }
        check("every wait without a limit has its reason here " + unknown, unknown.isEmpty());
        List<String> stale = new ArrayList<>();
        for (Map.Entry<String, Integer> e : used.entrySet()) if (e.getValue() == 0) stale.add(e.getKey());
        check("every reason here still has its wait (the list does not outlive the code) " + stale, stale.isEmpty());
        String shell = Files.readString(Path.of("src/main/java/org/daemoxcp/web/util/Shell.java"));
        int pour = shell.indexOf("public static Result pour(");
        String pourBody = pour < 0 ? "" : shell.substring(pour, shell.indexOf("public static Result runPanelPart(", pour));
        check("Shell.pour's only wait without a limit comes after its guard, which stops the tree",
                pourBody.contains("Thread guard = Thread.ofVirtual()") && pourBody.contains("ProcessStop.forceTree(p);")
                        && pourBody.indexOf("Thread guard") < pourBody.indexOf("p.waitFor();"));

        System.out.println("\n== 5. No output read to its end before a timed wait ==");
        // Read first, then waitFor(N): a command that hangs keeps its output open, the read never ends, and the
        // limit never comes. Until 18/12/2026 eight places did it.
        String[][] samples = {
            // PanelCertificate until 18/12/2026
            {"yes", """
                    ProcessBuilder pb = new ProcessBuilder(command);
                    Process p = org.daemoxcp.web.util.Shell.start(pb);
                    String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                    if (!p.waitFor(60, TimeUnit.SECONDS)) {"""},
            // MysqlTlsStatus until 18/12/2026: lines read in a loop, then the wait
            {"yes", """
                    ProcessBuilder pb = new ProcessBuilder(cmd);
                    Process p = org.daemoxcp.web.util.Shell.start(pb);
                    try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                        String line;
                        while ((line = br.readLine()) != null) all.append(line);
                    }
                    boolean finished = p.waitFor(15, TimeUnit.SECONDS);"""},
            // SoftwareVersions until 18/12/2026: the output read by a future
            {"no", """
                    ProcessBuilder pb = new ProcessBuilder(argv);
                    Process p = org.daemoxcp.web.util.Shell.start(pb);
                    java.util.concurrent.FutureTask<String> reading = new java.util.concurrent.FutureTask<>(
                            () -> new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
                    Thread.ofVirtual().start(reading);
                    if (!p.waitFor(10, TimeUnit.SECONDS)) {"""},
            // MysqlBackup: the timed wait is in a guard thread, the read here ends when the guard stops the process
            {"no", """
                    ProcessBuilder pb = new ProcessBuilder(cmd);
                    Process p = org.daemoxcp.web.util.Shell.start(pb);
                    Thread guard = Thread.ofVirtual().start(() -> {
                        try {
                            if (!p.waitFor(limit.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS)) p.destroyForcibly();
                        } catch (InterruptedException ignored) { }
                    });
                    try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                        while ((line = r.readLine()) != null) w.write(line);
                    }
                    int output = p.waitFor();"""},
        };
        boolean scanRight = true;
        for (String[] sample : samples) scanRight &= readsBeforeWait(sample[1].split("\n"), 0) == sample[0].equals("yes");
        check("the scan tells a read made here from one made by a thread or a future", scanRight);
        List<String> readFirst = new ArrayList<>();
        Map<String, Integer> readUsed = new LinkedHashMap<>();
        for (String[] a : READ_ALLOWED) readUsed.put(a[0] + " " + a[1], 0);
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            for (Path p : files.filter(x -> x.toString().endsWith(".java")).sorted().toList()) {
                if (p.getFileName().toString().equals("Shell.java")) continue;
                String[] src = Files.readString(p).split("\n", -1);
                for (int i = 0; i < src.length; i++) {
                    String start = src[i].replaceAll("//.*", "");
                    if (!start.contains("new ProcessBuilder(") && !start.contains("getRuntime().exec(")) continue;
                    if (!readsBeforeWait(src, i)) continue;
                    String at = p.getFileName() + ":" + (i + 1);
                    String why = null;
                    for (String[] a : READ_ALLOWED)
                        if (a[0].equals(p.getFileName().toString()) && start.contains(a[1])) {
                            why = a[2];
                            readUsed.merge(a[0] + " " + a[1], 1, Integer::sum);
                        }
                    System.out.println("    " + (why == null ? "READS FIRST  " : "allowed  ") + at + "  "
                            + (why == null ? start.trim() : "(" + why + ")"));
                    if (why == null) readFirst.add(at);
                }
            }
        }
        check("no command's output is read to its end before its timed wait " + readFirst, readFirst.isEmpty());
        List<String> readStale = new ArrayList<>();
        for (Map.Entry<String, Integer> e : readUsed.entrySet()) if (e.getValue() == 0) readStale.add(e.getKey());
        check("every reason here still has its read " + readStale, readStale.isEmpty());

        System.out.println("\n== 6. Every process built by hand has its reason ==");
        List<String> noReason = new ArrayList<>(), todo = new ArrayList<>();
        Map<String, Integer> handUsed = new LinkedHashMap<>();
        for (String[] a : HAND_BUILT) handUsed.put(a[0] + " " + a[1], 0);
        for (String[] a : HAND_BUILT_TWICE) handUsed.put(a[0] + " " + a[1], 0);
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            for (Path p : files.filter(x -> x.toString().endsWith(".java")).sorted().toList()) {
                String name = p.getFileName().toString();
                String[] src = Files.readString(p).split("\n", -1);
                for (int i = 0; i < src.length; i++) {
                    if (src[i].contains("TODO: migrate to Shell.run")) todo.add(name + ":" + (i + 1));
                    if (name.equals("Shell.java")) continue;
                    String start = src[i].replaceAll("//.*", "");
                    if (start.trim().startsWith("*") || !start.contains("new ProcessBuilder(") && !start.contains("getRuntime().exec(")) continue;
                    String two = start + (i + 1 < src.length ? src[i + 1] : "");
                    // The first reason that matches, in the lists' order: a line and the next one can hold two
                    // (pv's pipeline starts both halves on two lines in a row).
                    String why = null;
                    for (String[] a : HAND_BUILT)
                        if (why == null && a[0].equals(name) && two.contains(a[1])) {
                            why = a[2];
                            handUsed.merge(a[0] + " " + a[1], 1, Integer::sum);
                        }
                    for (String[] a : HAND_BUILT_TWICE)
                        if (why == null && a[0].equals(name) && two.contains(a[1])) {
                            why = a[2];
                            handUsed.merge(a[0] + " " + a[1], 1, Integer::sum);
                        }
                    System.out.println("    " + (why == null ? "NO REASON  " : "") + name + ":" + (i + 1) + "  "
                            + (why == null ? start.trim() : why));
                    if (why == null) noReason.add(name + ":" + (i + 1));
                }
            }
        }
        check("no \"TODO: migrate to Shell.run\" is left " + todo, todo.isEmpty());
        check("every process built by hand has its reason " + noReason, noReason.isEmpty());
        List<String> handStale = new ArrayList<>();
        for (String[] a : HAND_BUILT) if (handUsed.get(a[0] + " " + a[1]) != 1) handStale.add(a[0] + " " + a[1] + " x" + handUsed.get(a[0] + " " + a[1]));
        for (String[] a : HAND_BUILT_TWICE)
            if (handUsed.get(a[0] + " " + a[1]) != Integer.parseInt(a[3])) handStale.add(a[0] + " " + a[1] + " x" + handUsed.get(a[0] + " " + a[1]));
        check("every reason here matches exactly its processes " + handStale, handStale.isEmpty());

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
