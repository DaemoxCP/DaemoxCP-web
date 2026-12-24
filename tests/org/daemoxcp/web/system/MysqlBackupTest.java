package org.daemoxcp.web.system;

import org.daemoxcp.web.db.ListeningSocket;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

/**
 * A database's copy (MysqlBackup) with programs of the test's own in place of mysqldump: whole or not there, and no
 * mysqldump left running however it ends (23/12/2026: one was left when the disk was full or the copy was refused, and
 * held its transaction open). No MySQL is touched.
 *
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.MysqlBackupTest
 */
public class MysqlBackupTest {

    static int failed = 0;
    static Path base;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static void program(String name, String body) throws IOException {
        Path p = base.resolve(name);
        Files.writeString(p, "#!/bin/sh\n" + body + "\n");
        Files.setPosixFilePermissions(p, PosixFilePermissions.fromString("rwx------"));
        MysqlBackup.program = p.toString();
    }

    static List<String> left(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) return List.of();
        try (Stream<Path> s = Files.list(dir)) { return s.map(p -> p.getFileName().toString()).sorted().toList(); }
    }

    static boolean ends(AtomicReference<Process> p) throws InterruptedException {
        return p.get() != null && p.get().waitFor(10, java.util.concurrent.TimeUnit.SECONDS);
    }

    static final String FOREVER = "while :; do echo 'INSERT INTO t VALUES (1);'; done";

    public static void main(String[] args) throws Exception {
        base = Files.createTempDirectory("mysqlbackup");
        String program = MysqlBackup.program;
        Duration limit = MysqlBackup.limit;
        try (ListeningSocket ignored = new ListeningSocket(base.resolve("s"))) {
            Path dir = Files.createDirectories(base.resolve("copies")), file = dir.resolve("shop.sql");
            AtomicReference<Process> p = new AtomicReference<>();

            program("whole", "echo '/*!50017 DEFINER=`a`@`localhost` */ CREATE TRIGGER x'; echo 'CREATE DEFINER=`a`@`localhost` VIEW v'; printf 'caff\\303\\250\\n'");
            long lines = MysqlBackup.export("shop", "a-test's", file, null, p::set);
            check("one that ends well: every line, without the DEFINERs (" + Files.readString(file).strip().replace('\n', '|') + ")", lines == 3 && !Files.readString(file).contains("DEFINER")
                    && Files.readString(file).endsWith("caff\u00e8\n"));
            check("  its owner's alone, nothing left of its making", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)).equals("rw-------") && left(dir).equals(List.of("shop.sql")));
            Files.delete(file);

            String said = "";
            program("broken", "echo 'CREATE TABLE t'; echo 'mysqldump: Error 2013: Lost connection' >&2; exit 2");
            try { MysqlBackup.export("shop", "a-test's", file, null, p::set); } catch (IOException e) { said = e.getMessage(); }
            check("one that fails halfway: said with its own reason (" + said + "), no copy", said.contains("code: 2") && said.contains("Lost connection") && left(dir).isEmpty());

            // The copy refused while mysqldump writes: whoever follows it throws at the first ten thousand lines.
            program("forever", FOREVER);
            p.set(null);
            said = "";
            try {
                MysqlBackup.export("shop", "a-test's", file, l -> { throw new IllegalStateException("stopped by the test"); }, p::set);
            } catch (IllegalStateException e) {
                said = e.getMessage();
            }
            check("one stopped by who follows it (" + said + "): mysqldump ended too, no copy", said.equals("stopped by the test") && ends(p) && left(dir).isEmpty());

            p.set(null);
            said = "";
            try {
                MysqlBackup.export("shop", "a-test's", file, null, x -> { p.set(x); throw new IllegalStateException("not wanted"); });
            } catch (IllegalStateException e) {
                said = e.getMessage();
            }
            check("  refused as soon as it starts: the same", said.equals("not wanted") && ends(p) && left(dir).isEmpty());

            p.set(null);
            said = "";
            Thread job = Thread.currentThread();
            // Its output closed first: what stopping it does, and what is read here can end before the process is seen to.
            Thread stopper = new Thread(() -> {
                try { Thread.sleep(500); } catch (InterruptedException e) { return; }
                try { p.get().getInputStream().close(); } catch (IOException e) { /* the process is stopped all the same */ }
                p.get().destroy();
            });
            stopper.start();
            try { MysqlBackup.export("shop", "a-test's", file, null, p::set); } catch (IOException e) { said = e.getMessage(); }
            stopper.join();
            check("  stopped by a person: said (" + said + "), no copy", said.contains("exited with code") && ends(p) && left(dir).isEmpty() && !job.isInterrupted());

            MysqlBackup.limit = Duration.ofMillis(700);
            program("hangs", "exec sleep 600");
            p.set(null);
            said = "";
            try { MysqlBackup.export("shop", "a-test's", file, null, p::set); } catch (IOException e) { said = e.getMessage(); }
            check("one that hangs: stopped at its limit (" + said + "), no copy", said.contains("did not end within") && ends(p) && left(dir).isEmpty());

            // The file cannot be made: nothing is started.
            p.set(null);
            said = "";
            MysqlBackup.limit = limit;
            program("forever", FOREVER);
            Files.writeString(HalfMade.start(file), "another's");
            try { MysqlBackup.export("shop", "a-test's", file, null, p::set); } catch (IOException e) { said = e.getClass().getSimpleName(); }
            check("the same copy being made already: refused (" + said + "), mysqldump never started", said.equals("FileAlreadyExistsException") && p.get() == null);
        } finally {
            MysqlBackup.program = program;
            MysqlBackup.limit = limit;
            try (Stream<Path> s = Files.walk(base)) { s.sorted(Comparator.reverseOrder()).forEach(x -> x.toFile().delete()); }
        }
        String src = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/MysqlBackup.java"));
        check("in the source: the file made before mysqldump starts", src.indexOf("Files.createFile(file") > 0 && src.indexOf("Files.createFile(file") < src.indexOf("Shell.start(pb)"));
        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
