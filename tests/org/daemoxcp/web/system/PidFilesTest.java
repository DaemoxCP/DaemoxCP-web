package org.daemoxcp.web.system;

import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.ToIntFunction;

/**
 * The pid files of the web and the work part, read by root from a folder their user writes in (security review
 * 01/12/2026, F56, F66). The web part's were read with Files.readString, the work part's after a separate check: a FIFO
 * made root wait for ever, a link to /dev/zero or a huge sparse file ran it out of memory, and swapping the file between
 * the check and the read was enough. Now one open that never waits nor follows a link, a regular file only, 16 bytes
 * at most (PidFiles, NativeFiles.readSmallFile); and once a part is stopped, every host process of its user is ended.
 *
 * <p>Each read is run with a limit of three seconds: one that waits longer, or ends in an error (OutOfMemoryError), fails.
 * Then the race: a thread swaps the pid file with a FIFO by rename(2) while the reads go on. Then the end of the
 * processes, with user nobody (skipped if the host runs any): a host's one ended, a jail's one with the same uid left.
 *
 * Run it on the VM as root, from the project's folder:
 *   java -cp tests:daemoxcp-web.jar org.daemoxcp.web.system.PidFilesTest
 */
public class PidFilesTest {

    static int failed = 0;
    static final int WAITED = -99, BROKE = -98;
    static final ExecutorService POOL = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "pid-read");
        t.setDaemon(true);
        return t;
    });

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static String sh(String... cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        p.waitFor();
        return out + "\n[exit " + p.exitValue() + "]";
    }

    /** The read, within three seconds: WAITED if it took longer, BROKE if it threw (an OutOfMemoryError, say). */
    static int timed(ToIntFunction<Path> reader, Path f) {
        Future<Integer> r = POOL.submit(() -> reader.applyAsInt(f));
        try {
            return r.get(3, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            return WAITED;
        } catch (ExecutionException e) {
            System.out.println("    (" + e.getCause() + ")");
            return BROKE;
        } catch (InterruptedException e) {
            return BROKE;
        }
    }

    public static void main(String[] args) throws Exception {
        source();
        if (!"root".equals(System.getProperty("user.name"))) {
            System.out.println("  (not root: the reads are run on the VM, as root)");
        } else {
            Path base = Files.createTempDirectory(Path.of("/var/tmp"), "pid-files-test-");
            try {
                reads(base);
                stale(base);
                race(base);
                ends();
            } finally {
                sh("rm", "-rf", base.toString());
            }
        }
        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static void source() throws Exception {
        System.out.println("\n== 1. The source ==");
        String web = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/PanelSeparation.java"));
        String work = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/WorkPart.java"));
        check("both parts read their pid files through PidFiles",
                web.contains("static int readPid(Path f) {\n        return PidFiles.read(f);\n    }")
                        && work.contains("static int readPid(Path f) {\n        return PidFiles.read(f);\n    }"));
        // The code alone: its comment tells how they were read before.
        String pid = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/PidFiles.java"))
                .replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("//[^\n]*", "");
        check("  PidFiles reads through NativeFiles only", pid.contains("NativeFiles.readSmallFile(f, MAX_BYTES)")
                && !java.util.regex.Pattern.compile("(?<![A-Za-z])Files\\.(read|lines|newInputStream|newByteChannel|newBufferedReader)").matcher(pid).find());
        for (String[] part : new String[][]{{"the web part", web}, {"the work part", work}}) {
            String text = part[1];
            int stop = text.indexOf("public static synchronized void stop() {"), left = text.indexOf("static void stopLeftover() {");
            String stopBody = stop < 0 ? "" : text.substring(stop, text.indexOf("\n    }\n", stop));
            String leftBody = left < 0 ? "" : text.substring(left, text.indexOf("\n    }\n", left));
            check("  " + part[0] + "'s user's processes ended at its stop and before its start, then its stale pid files removed",
                    stopBody.contains("endUsersProcesses();") && leftBody.contains("if (endUsersProcesses()) PidFiles.removeStale(supervisorPid(), "));
        }
    }

    static void reads(Path base) throws Exception {
        System.out.println("\n== 2. What may be in the place of a pid file ==");
        Path good = base.resolve("good.pid");
        Files.writeString(good, "4242\n");
        check("a pid file: " + timed(PidFiles::read, good) + ", the web part's " + timed(PanelSeparation::readPid, good)
                        + ", the work part's " + timed(WorkPart::readPid, good),
                timed(PidFiles::read, good) == 4242 && timed(PanelSeparation::readPid, good) == 4242 && timed(WorkPart::readPid, good) == 4242);

        Path fifo = base.resolve("fifo.pid");
        sh("mkfifo", fifo.toString());
        Path toGood = base.resolve("link-good.pid"), toZero = base.resolve("link-zero.pid"), toFifo = base.resolve("link-fifo.pid");
        Files.createSymbolicLink(toGood, good);
        Files.createSymbolicLink(toZero, Path.of("/dev/zero"));
        Files.createSymbolicLink(toFifo, fifo);
        Path huge = base.resolve("huge.pid");
        try (RandomAccessFile f = new RandomAccessFile(huge.toFile(), "rw")) {
            f.setLength(4L << 30);
        }
        Path big = base.resolve("big.pid");
        Files.writeString(big, "4242" + " ".repeat(20) + "\n");
        Path letters = base.resolve("letters.pid"), longer = base.resolve("long.pid"), empty = base.resolve("empty.pid"), folder = base.resolve("folder.pid");
        Files.writeString(letters, "42x\n");
        Files.writeString(longer, "99999999999\n");
        Files.writeString(empty, "");
        Files.createDirectory(folder);
        Path real = base.resolve("real"), linkedFolder = base.resolve("linked");
        Files.createDirectory(real);
        Files.writeString(real.resolve("in.pid"), "4242\n");
        Files.createSymbolicLink(linkedFolder, real);
        Object[][] cases = {
                {"a FIFO, which would wait for a writer", fifo},
                {"a link to the pid file", toGood},
                {"a link to /dev/zero", toZero},
                {"a link to a FIFO", toFifo},
                {"a 4 GB sparse file", huge},
                {"a file of more than 16 bytes", big},
                {"letters", letters},
                {"more digits than a pid", longer},
                {"an empty file", empty},
                {"a folder", folder},
                {"nothing there", base.resolve("missing.pid")},
                {"a pid file in a folder reached through a link", linkedFolder.resolve("in.pid")},
        };
        for (Object[] c : cases) {
            Path p = (Path) c[1];
            int any = timed(PidFiles::read, p), web = timed(PanelSeparation::readPid, p), work = timed(WorkPart::readPid, p);
            check(c[0] + ": none, at once (" + any + ", " + web + ", " + work + ")", any == -1 && web == -1 && work == -1);
        }
        // A FIFO someone holds open and has written a pid into: what it holds is not read either, it is not a file.
        Path fed = base.resolve("fed.pid");
        sh("mkfifo", fed.toString());
        try (RandomAccessFile writer = new RandomAccessFile(fed.toFile(), "rw")) {
            writer.write("4242\n".getBytes(StandardCharsets.US_ASCII));
            int any = timed(PidFiles::read, fed);
            check("a FIFO with a pid written into it: none, at once (" + any + ")", any == -1);
        }
    }

    /** What a start finds under the pid files' names, removed: a link never followed, a folder with things in it left. */
    static void stale(Path base) throws Exception {
        System.out.println("\n== 3. The pid files left, before a start ==");
        Path run = Files.createDirectory(base.resolve("stale"));
        Path file = run.resolve("a.pid"), fifo = run.resolve("b.pid"), link = run.resolve("c.pid"), empty = run.resolve("d.pid"),
                full = run.resolve("e.pid"), target = base.resolve("target");
        Files.writeString(file, "4242\n");
        sh("mkfifo", fifo.toString());
        Files.writeString(target, "kept");
        Files.createSymbolicLink(link, target);
        Files.createDirectory(empty);
        check("a file, a FIFO, a link and an empty folder: removed, the link's target kept",
                PidFiles.removeStale(file, fifo, link, empty, run.resolve("missing.pid"))
                        && !Files.exists(file, java.nio.file.LinkOption.NOFOLLOW_LINKS) && !Files.exists(fifo, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                        && !Files.exists(link, java.nio.file.LinkOption.NOFOLLOW_LINKS) && !Files.exists(empty, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                        && Files.readString(target).equals("kept"));
        Files.createDirectory(full);
        Files.writeString(full.resolve("x"), "x");
        check("a folder with something in it: left, and said", !PidFiles.removeStale(full) && Files.isDirectory(full));
    }

    /** F66: the pid file swapped with a FIFO, by rename(2), while the reads go on. */
    static void race(Path base) throws Exception {
        System.out.println("\n== 4. The pid file swapped with a FIFO while it is read ==");
        Path run = Files.createDirectory(base.resolve("race"));
        Path pid = run.resolve("work-supervisor.pid"), spare = run.resolve("spare"), held = run.resolve("held");
        Files.writeString(pid, "4242\n");
        sh("mkfifo", spare.toString());
        AtomicBoolean going = new AtomicBoolean(true);
        long[] swaps = {0};
        Thread racer = new Thread(() -> {
            try {
                while (going.get()) {
                    Files.move(pid, held, StandardCopyOption.ATOMIC_MOVE);
                    Files.move(spare, pid, StandardCopyOption.ATOMIC_MOVE);
                    Files.move(held, spare, StandardCopyOption.ATOMIC_MOVE);
                    swaps[0]++;
                }
            } catch (Exception e) {
                System.out.println("    (the racer stopped: " + e + ")");
            }
        }, "racer");
        racer.setDaemon(true);
        racer.start();
        int reads = 0, pids = 0, none = 0, other = 0;
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < end) {
            int r = timed(WorkPart::readPid, pid);
            reads++;
            if (r == 4242) pids++;
            else if (r == -1) none++;
            else { other++; System.out.println("    a read gave " + r); break; }
        }
        going.set(false);
        racer.join(2000);
        check(reads + " reads during " + swaps[0] + " swaps: the pid " + pids + " times, none " + none + " times, never a wait",
                other == 0 && reads > 100 && swaps[0] > 100 && pids > 0 && none > 0);
    }

    static void ends() throws Exception {
        System.out.println("\n== 5. A part's user's processes ended ==");
        check("a name that is not a user's: nothing done", !PidFiles.endAll("nobody; reboot") && !PidFiles.endAll("-1"));
        // A part's user not made yet (a clean install's first start): nothing of it runs, said at once, no "LEFT".
        if (sh("/usr/bin/id", "-u", "daemoxcp_none").endsWith("[exit 0]")) System.out.println("  (SKIPPED: daemoxcp_none is a user here)");
        else {
            long t0 = System.nanoTime();
            boolean none = PidFiles.endAll("daemoxcp_none");
            long ms = (System.nanoTime() - t0) / 1_000_000;
            check("a user that does not exist: nothing of it runs, said at once (" + ms + " ms)", none && ms < 1000);
        }
        if (!sh("/bin/pgrep", "-j", "none", "-U", "nobody").endsWith("[exit 1]")) {
            System.out.println("  (SKIPPED: this host runs processes of nobody, which the test would end)");
            return;
        }
        Process host = new ProcessBuilder("/usr/sbin/chroot", "-u", "nobody", "-g", "nobody", "-G", "nobody", "/", "/bin/sleep", "300").start();
        String jail = sh("/usr/sbin/jls", "name").lines().findFirst().orElse("");
        Process jailed = jail.isEmpty() || jail.startsWith("[exit") ? null
                : new ProcessBuilder("/usr/sbin/jexec", "-U", "nobody", jail, "/bin/sleep", "300").start();
        try {
            Thread.sleep(500);
            check("  a process of nobody on the host" + (jailed == null ? "" : ", and one in the jail " + jail),
                    host.isAlive() && (jailed == null || jailed.isAlive()));
            check("ended: every host process of nobody", PidFiles.endAll("nobody") && host.waitFor(5, TimeUnit.SECONDS));
            if (jailed != null) check("  the jail's, same uid, left alone", jailed.isAlive());
        } finally {
            host.destroyForcibly();
            if (jailed != null) {
                sh("/bin/kill", "-KILL", String.valueOf(jailed.pid()));
                jailed.waitFor(5, TimeUnit.SECONDS);
            }
        }
    }
}
