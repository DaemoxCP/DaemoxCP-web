package org.daemoxcp.web.system;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Root writes nothing with a fixed name in /tmp (28/11/2026). On the VM, user nobody made root overwrite a file of
 * /etc through the MySQL certificate's challenge, and became the owner of my.cnf through its rewrite for MySQL 8.4.
 *
 *  1. the certificate challenge's folder (CertbotChallenge): root's only, new each time, its hook writing inside it,
 *     removed without following links, every folder removed at startup, certbot stopped with its hook;
 *  2. a file of root's replaced in one step next to it (AtomicReplace): the content, the permissions, nothing left;
 *  3. the startup step (OldTempFiles): only root's plain files with the old names; Kafka's leftovers only when they
 *     belong to a user that no longer exists, and only when there is no kafka user;
 *  4. in the sources: no fixed name in /tmp anywhere in the panel's code (only mktemp's templates), and the Kafka
 *     uninstall removes the pid files and the JVM's folder.
 *
 * As root on FreeBSD it also tries what user nobody could do (su -m nobody). Run it from the project's folder, or from
 * a folder that links src/:
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.RootTempFilesTest
 */
public class RootTempFilesTest {

    private static int failures = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failures++;
    }

    static final boolean ROOT = "root".equals(System.getProperty("user.name"));
    static final boolean FREEBSD = System.getProperty("os.name", "").toLowerCase().contains("freebsd");
    static final String ID = "0123456789abcdef0123456789abcdef";

    static String perms(Path p) throws IOException {
        return PosixFilePermissions.toString(Files.getPosixFilePermissions(p, LinkOption.NOFOLLOW_LINKS));
    }

    /** A command as user nobody: true if it succeeded. */
    static boolean asNobody(String command) throws Exception {
        Process p = new ProcessBuilder("su", "-m", "nobody", "-c", command).redirectErrorStream(true).start();
        p.getInputStream().readAllBytes();
        return p.waitFor(20, TimeUnit.SECONDS) && p.exitValue() == 0;
    }

    public static void main(String[] args) throws Exception {
        Path base = Files.createTempDirectory("root-temp-files");
        // Open to everyone: what keeps nobody out must be the challenges' own folders, not this one.
        Files.setPosixFilePermissions(base, PosixFilePermissions.fromString("rwxr-xr-x"));
        try {
            challenge(base);
            atomicReplace(base);
            pfTest(base);
            startup(base);
            sources();
        } finally {
            try (Stream<Path> all = Files.walk(base)) {
                for (Path p : all.sorted((a, b) -> b.compareTo(a)).toList()) Files.deleteIfExists(p);
            }
        }
        System.out.println(failures == 0 ? "\nAll checks passed." : "\nFailed checks: " + failures);
        if (failures > 0) System.exit(1);
    }

    static void challenge(Path base) throws Exception {
        System.out.println("== The certificate challenge's folder");
        Path before = CertbotChallenge.root;
        CertbotChallenge.root = base.resolve("le-challenges");
        try {
            check("an id is the panel's: 32 hex digits, nothing else", CertbotChallenge.validId(ID) && !CertbotChallenge.validId("../etc")
                    && !CertbotChallenge.validId(ID.toUpperCase()) && !CertbotChallenge.validId(ID + "0") && !CertbotChallenge.validId(null));
            boolean refused;
            try { CertbotChallenge.folder("x/../../etc"); refused = false; } catch (IllegalArgumentException e) { refused = true; }
            check("a path is never a challenge's folder", refused);

            Path dir = CertbotChallenge.create(ID);
            check("made: the challenges' folder and this one, root's only (rwx------)", perms(CertbotChallenge.root).equals("rwx------")
                    && perms(dir).equals("rwx------") && dir.getParent().equals(CertbotChallenge.root));
            Path hook = CertbotChallenge.hook(ID);
            String text = Files.readString(hook);
            check("the hook: only root runs it, it writes inside the folder, never in /tmp", perms(hook).equals("rwx------")
                    && text.contains(CertbotChallenge.validation(ID).toString()) && text.contains(CertbotChallenge.go(ID).toString())
                    && !text.replace(dir.toString() + "/", "").replace("#!/bin/sh", "").contains("/"));
            boolean again;
            try { CertbotChallenge.create(ID); again = true; } catch (java.nio.file.FileAlreadyExistsException e) { again = false; }
            check("a challenge that is already there is not made again", !again);

            // The hook as certbot runs it: it writes the value and the domain, then waits for "go".
            ProcessBuilder pb = new ProcessBuilder("/bin/sh", hook.toString()).redirectErrorStream(true);
            pb.environment().put("CERTBOT_VALIDATION", "value-123");
            pb.environment().put("CERTBOT_DOMAIN", "mysql.example.net");
            Process h = pb.start();
            Path val = CertbotChallenge.validation(ID);
            for (int i = 0; i < 50 && !Files.isRegularFile(val); i++) Thread.sleep(100);
            check("the hook wrote the value and the domain in the folder, root's only whatever the umask", Files.isRegularFile(val)
                    && Files.readAllLines(val).equals(List.of("value-123", "mysql.example.net")) && perms(val).equals("rw-------"));
            check("... and waits for go", h.isAlive());
            Files.writeString(CertbotChallenge.go(ID), "go");
            check("with go it ends, successfully", h.waitFor(10, TimeUnit.SECONDS) && h.exitValue() == 0);

            if (ROOT && FREEBSD) {
                check("as nobody: no link can be put in the folder", !asNobody("ln -s /etc/passwd " + dir.resolve("validation2.txt")));
                check("as nobody: the folder cannot even be listed", !asNobody("ls " + dir));
                check("as nobody: no other challenge can be made next to it", !asNobody("mkdir " + CertbotChallenge.root.resolve("x")));
            } else System.out.println("  SKIPPED what nobody cannot do: run it as root on FreeBSD");

            // A link in the folder (only root could put one): the link goes, never what it points to.
            Path target = base.resolve("target.txt");
            Files.writeString(target, "KEEP");
            Files.createSymbolicLink(dir.resolve("link"), target);
            CertbotChallenge.remove(ID);
            check("removed: the folder and what is in it", !Files.exists(dir, LinkOption.NOFOLLOW_LINKS));
            check("... a link removed, never followed", readOrEmpty(target).equals("KEEP"));

            // The folder itself replaced by a link to another folder: the link goes, the other folder stays whole.
            Path other = Files.createDirectory(base.resolve("other"));
            Files.writeString(other.resolve("file"), "KEEP");
            Files.createSymbolicLink(CertbotChallenge.folder(ID), other);
            CertbotChallenge.remove(ID);
            check("a challenge's name that is a link: the link removed, the folder it points to untouched",
                    !Files.exists(CertbotChallenge.folder(ID), LinkOption.NOFOLLOW_LINKS) && readOrEmpty(other.resolve("file")).equals("KEEP"));

            CertbotChallenge.create(ID);
            CertbotChallenge.create("fedcba9876543210fedcba9876543210");
            Files.writeString(CertbotChallenge.root.resolve("notes.txt"), "not a challenge");
            check("at startup every challenge goes, nothing else", CertbotChallenge.removeAll() == 2
                    && Files.exists(CertbotChallenge.root.resolve("notes.txt")) && CertbotChallenge.removeAll() == 0);
            CertbotChallenge.remove("not-an-id");
            check("removing with an id that is not one does nothing", Files.exists(CertbotChallenge.root.resolve("notes.txt")));

            // certbot and its hook: stopping certbot alone left the hook waiting for ten minutes.
            Process certbot = new ProcessBuilder("/bin/sh", "-c", "sleep 300 & wait").start();
            Thread.sleep(500);
            List<ProcessHandle> children = certbot.descendants().toList();
            CertbotChallenge.stop(certbot);
            Thread.sleep(500);
            check("stopped: certbot and what it started", !certbot.isAlive() && !children.isEmpty() && children.stream().noneMatch(ProcessHandle::isAlive));
            CertbotChallenge.stop(null);
        } finally {
            CertbotChallenge.root = before;
        }
    }

    static void atomicReplace(Path base) throws Exception {
        System.out.println("\n== A file of root's replaced in one step");
        Path dir = Files.createDirectory(base.resolve("etc-mysql"));
        Path cnf = dir.resolve("my.cnf");
        Files.writeString(cnf, "[mysqld]\nold\n");
        Files.setPosixFilePermissions(cnf, PosixFilePermissions.fromString("rw-------"));
        AtomicReplace.lines(cnf, List.of("[mysqld]", "host_cache_size = 0"), "rw-r--r--");
        List<Path> left;
        try (Stream<Path> s = Files.list(dir)) { left = s.toList(); }
        check("the new text, rw-r--r--", Files.readString(cnf).equals("[mysqld]\nhost_cache_size = 0\n") && perms(cnf).equals("rw-r--r--"));
        check("nothing else left next to it", left.equals(List.of(cnf)));
        check("owned by whoever replaced it (root on the server), not by whoever made a name first",
                Files.getOwner(cnf).getName().equals(System.getProperty("user.name")));
        boolean failed;
        try { AtomicReplace.lines(dir.resolve("no-such-folder").resolve("x"), List.of("x"), "rw-r--r--"); failed = false; }
        catch (IOException e) { failed = true; }
        check("a folder that is not there: an error, nothing written", failed);
    }

    static void pfTest(Path base) throws Exception {
        System.out.println("\n== pf.conf's new file (PfConfFile)");
        if (!(ROOT && FREEBSD)) {
            System.out.println("  SKIPPED pfctl -nf: run it as root on FreeBSD");
            return;
        }
        Path dir = Files.createDirectory(base.resolve("etc-pf"));
        Path conf = dir.resolve("pf.conf");
        Files.writeString(conf, "pass all\n");
        org.daemoxcp.web.security.PfConfFileTest.useBackups(dir.resolve("backups"));
        try {
            org.daemoxcp.web.security.PfConfFile.Replaced good = org.daemoxcp.web.security.PfConfFile.replace(conf, "pass all\nblock in all\n");
            List<Path> left;
            try (Stream<Path> s = Files.list(dir)) { left = s.filter(p -> !p.getFileName().toString().equals("backups")).toList(); }
            check("pfctl -nf on a new file next to pf.conf: accepted, and only pf.conf is left " + left,
                    good.done() && left.equals(List.of(conf)));
            org.daemoxcp.web.security.PfConfFile.Replaced bad = org.daemoxcp.web.security.PfConfFile.replace(conf, "this is not pf\n");
            try (Stream<Path> s = Files.list(dir)) { left = s.filter(p -> !p.getFileName().toString().equals("backups")).toList(); }
            check("a text pf refuses: refused, and the new file is gone too " + left, !bad.done() && left.equals(List.of(conf)));
        } finally {
            org.daemoxcp.web.security.PfConfFileTest.useBackups(null);
        }
    }

    static void startup(Path base) throws Exception {
        System.out.println("\n== At startup: what root left");
        Path tmp = Files.createDirectory(base.resolve("tmp")), run = Files.createDirectory(base.resolve("run"));
        Path tb = OldTempFiles.tmp, rb = OldTempFiles.varRun;
        String ob = OldTempFiles.owner;
        java.util.function.Predicate<String> ub = OldTempFiles.userExists;
        Path cb = CertbotChallenge.root;
        OldTempFiles.tmp = tmp;
        OldTempFiles.varRun = run;
        OldTempFiles.owner = System.getProperty("user.name");
        CertbotChallenge.root = base.resolve("challenges-startup");
        try {
            String[] ours = { "le-hook-" + ID + ".sh", "le-val-" + ID + ".txt", "le-go-" + ID, "my.cnf.panel-84", "my.cnf.panel-84fix",
                    "my.cnf.panel-84add", Product.SLUG + "-pf.test.conf" };
            for (String n : ours) Files.writeString(tmp.resolve(n), "x");
            String[] others = { "le-hook-short.sh", "my.cnf.panel-85", "auth-log123", "le-val-" + ID + ".txt.bak" };
            for (String n : others) Files.writeString(tmp.resolve(n), "x");
            Path target = base.resolve("target-startup.txt");
            Files.writeString(target, "KEEP");
            Files.createSymbolicLink(tmp.resolve("le-val-fedcba9876543210fedcba9876543210.txt"), target);
            if (ROOT) {
                // made before by another user: not the panel's
                Path theirs = tmp.resolve("le-go-fedcba9876543210fedcba9876543210");
                Files.writeString(theirs, "x");
                Files.setOwner(theirs, theirs.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName("nobody"));
            }
            int removed = OldTempFiles.removeOldTmpFiles();
            check("root's plain files with the old names: all " + ours.length + " removed", removed == ours.length
                    && Stream.of(ours).noneMatch(n -> Files.exists(tmp.resolve(n), LinkOption.NOFOLLOW_LINKS)));
            check("other names stay", Stream.of(others).allMatch(n -> Files.exists(tmp.resolve(n))));
            check("a link with one of the names stays, and what it points to too", Files.isSymbolicLink(tmp.resolve("le-val-fedcba9876543210fedcba9876543210.txt"))
                    && readOrEmpty(target).equals("KEEP"));
            if (ROOT) check("a file of another user with one of the names stays", Files.exists(tmp.resolve("le-go-fedcba9876543210fedcba9876543210")));
            check("again: nothing more", OldTempFiles.removeOldTmpFiles() == 0);

            // Kafka's leftovers: owned by a user id with no user.
            Path pid = run.resolve("kafka.pid"), cpid = run.resolve("kafka_connect.pid"), jvm = tmp.resolve("hsperfdata_kafka");
            Files.writeString(pid, "16248");
            Files.writeString(cpid, "6123");
            Files.createDirectory(jvm);
            Files.writeString(jvm.resolve("16248"), "perf");
            if (ROOT && FREEBSD) {
                for (Path p : List.of(pid, cpid, jvm, jvm.resolve("16248"))) chown("987654", p);
                OldTempFiles.userExists = name -> true;
                OldTempFiles.run();
                check("with a kafka user: nothing of Kafka's is touched", Files.exists(pid) && Files.exists(cpid) && Files.isDirectory(jvm));
                OldTempFiles.userExists = name -> false;
                Files.createSymbolicLink(jvm.resolve("link"), target);
                check("the JVM's folder with a link in it: kept (the pid files go)", OldTempFiles.removeKafkaLeftovers() == 2
                        && Files.isDirectory(jvm) && readOrEmpty(target).equals("KEEP"));
                Files.delete(jvm.resolve("link"));
                check("without a kafka user, owned by a user that no longer exists: removed", OldTempFiles.removeKafkaLeftovers() == 1
                        && !Files.exists(pid) && !Files.exists(cpid) && !Files.exists(jvm));
                Files.writeString(pid, "1");
                check("a pid file of an existing user (root) stays", OldTempFiles.removeKafkaLeftovers() == 0 && Files.exists(pid));
                Files.delete(pid);
            } else System.out.println("  SKIPPED Kafka's leftovers: they need chown to a user id with no user (root on FreeBSD)");

            CertbotChallenge.create(ID);
            OldTempFiles.userExists = name -> true;
            OldTempFiles.run();
            check("the step itself: the challenges a restart left go too", !Files.exists(CertbotChallenge.folder(ID)));
        } finally {
            OldTempFiles.tmp = tb;
            OldTempFiles.varRun = rb;
            OldTempFiles.owner = ob;
            OldTempFiles.userExists = ub;
            CertbotChallenge.root = cb;
        }
    }

    static void chown(String uid, Path p) throws Exception {
        Process c = new ProcessBuilder("chown", "-h", uid, p.toString()).redirectErrorStream(true).start();
        c.getInputStream().readAllBytes();
        c.waitFor(10, TimeUnit.SECONDS);
    }

    static String readOrEmpty(Path p) {
        try { return Files.readString(p, StandardCharsets.UTF_8); } catch (IOException e) { return ""; }
    }

    /** /tmp/ itself, not /var/tmp/. */
    static final java.util.regex.Pattern TMP = java.util.regex.Pattern.compile("(?<![A-Za-z0-9_.-])/tmp/");

    static void sources() throws Exception {
        System.out.println("\n== In the sources");
        Path src = Path.of("src/main/java");
        if (!Files.isDirectory(src)) {
            check("the sources are here (run it from the project's folder)", false);
            return;
        }
        List<String> found = new ArrayList<>();
        try (Stream<Path> all = Files.walk(src)) {
            for (Path f : all.filter(p -> p.toString().endsWith(".java")).toList()) {
                List<String> lines = Files.readAllLines(f);
                for (int i = 0; i < lines.size(); i++) {
                    String l = lines.get(i), t = l.strip();
                    if (!TMP.matcher(l).find() || t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") || t.startsWith("#")) continue;
                    String code = l.contains("//") && !l.contains("\"//") ? l.substring(0, l.indexOf("//")) : l;
                    if (!TMP.matcher(code).find()) continue;
                    if (code.matches(".*mktemp( -d)? /tmp/[A-Za-z0-9_.-]+\\.XXXXXX.*")) continue;
                    if (code.contains("\"/tmp/hsperfdata_kafka\"")) continue; // removed by the uninstall, never written
                    // MySQL's package's own socket: never written, only connected to once the listener is known to be
                    // MySQL's (MysqlLocal, the installation script's sockstat check).
                    if (!TMP.matcher(code.replaceAll("/tmp/mysql\\.sock(?![A-Za-z0-9_.-])", "")).find()) continue;
                    found.add(src.relativize(f) + ":" + (i + 1) + " " + t);
                }
            }
        }
        check("no fixed name in /tmp in the panel's code (only mktemp's templates)", found.isEmpty());
        for (String s : found) System.out.println("      " + s);
        check("the Kafka uninstall removes the pid files and the JVM's folder", KafkaUninstall.PATHS.containsAll(
                List.of("/var/run/kafka.pid", "/var/run/kafka_connect.pid", "/tmp/hsperfdata_kafka")));
    }
}
