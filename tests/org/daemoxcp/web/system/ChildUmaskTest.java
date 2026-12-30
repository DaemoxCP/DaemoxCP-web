package org.daemoxcp.web.system;

import org.daemoxcp.web.util.Shell;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * The panel's umask (the owner's choice "A", 30/11/2026): the panel's own files private (077, its rc.d script), the
 * programs it starts with 022, as rc gives every service at boot (Shell.CHILD_UMASK).
 *
 *  1. the command a child gets: behind "umask 022 && exec", the program by its absolute path; a program that is not
 *     there, or a file that cannot run, or a command started again, left as it was;
 *  2. running, from a JVM with umask 077 like the panel's: every way a child starts gets 022 (run, runShell, start of a
 *     builder made elsewhere, a pipeline, an environment of its own, as another user), it is the program itself (the
 *     same pid), its arguments and exit code as given, a missing program the same error as before; what Java writes
 *     stays the panel's (0600), what a child writes is 0644;
 *  3. the parts of the panel: started with runPanelPart they keep 077; in the work part nothing is wrapped (no shell);
 *  4. the rc.d script: the line in the template after the log's, the migration of a script of before (the same text
 *     as a new one, once, its mode kept, the copy kept), left alone when set by hand, not the panel's, a link, not
 *     root's; sh -n accepts it;
 *  5. in the sources: only PanelSeparation and WorkPart start a part, and every start adds the line;
 *  6. what the 022 of a service showed (ServiceDataFolders): Kafka's topics and logs and MySQL's data, with the copies
 *     rollback-panel.sh keeps, closed to the other users at every start, only the service's own folders, never
 *     through a link, once; the installers and KafkaStorage make them so.
 *
 * On the VM, as root, from the project's folder (it reads src/ and starts sh, procstat, chroot). It runs its checks in a
 * JVM of its own started with umask 077, the panel's, so that a child that inherited it would show:
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.ChildUmaskTest
 */
public class ChildUmaskTest {

    private static int failures = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failures++;
    }

    @SuppressWarnings("unchecked")
    static List<String> forChild(List<String> cmd, Map<String, String> environment) throws Exception {
        var m = Shell.class.getDeclaredMethod("forChild", List.class, Map.class);
        m.setAccessible(true);
        return (List<String>) m.invoke(null, cmd, environment);
    }

    static List<String> forChild(List<String> cmd) throws Exception {
        return forChild(cmd, Map.of());
    }

    @SuppressWarnings("unchecked")
    static List<String> prefix() throws Exception {
        var f = Shell.class.getDeclaredField("UMASK_PREFIX");
        f.setAccessible(true);
        return (List<String>) f.get(null);
    }

    static List<String> wrapped(String... cmd) throws Exception {
        List<String> l = new ArrayList<>(prefix());
        l.addAll(List.of(cmd));
        return l;
    }

    static String mode(Path p) throws IOException {
        return PosixFilePermissions.toString(Files.getPosixFilePermissions(p, LinkOption.NOFOLLOW_LINKS));
    }

    public static void main(String[] args) throws Exception {
        if (!"root".equals(System.getProperty("user.name"))) {
            System.out.println("needs root (on the VM): it starts commands as another user and reads processes' umask");
            System.exit(1);
        }
        if (args.length == 0) {
            // This JVM's umask is whoever started it (the suite: 022). The checks run in one started with 077, the
            // panel's: there a child that inherited the umask would show 0077.
            String java = System.getProperty("java.home") + "/bin/java";
            String cp = System.getProperty("java.class.path");
            String tmp = System.getProperty("java.io.tmpdir");
            // Started as a part of the panel is (runPanelPart, never wrapped): it starts even with the wrapper broken.
            Shell.Result r = Shell.runPanelPart(Duration.ofMinutes(5), null, "/bin/sh", "-c", "umask 077 && exec \"$0\" \"$@\"", java,
                    "-Djava.io.tmpdir=" + tmp, "-Ddaemoxcp.by.hand.dir=" + tmp, "-cp", cp, ChildUmaskTest.class.getName(), "--inside");
            System.out.print(r.output());
            // Green only if the checks really ran there and passed: a JVM that never started says nothing.
            boolean ran = r.output().contains("== 5. In the sources ==");
            if (!ran) System.out.println("  FAILED the checks did not run in a JVM with umask 077 (exit " + r.exitCode() + ")");
            System.exit(ran && r.exitCode() == 0 && r.output().contains("\nALL OK") ? 0 : 1);
        }
        if (args[0].equals("--storage-probe")) {
            // a JVM with umask 022: KafkaStorage gives the folder its rights itself
            KafkaStorage.data = Path.of(args[1]);
            KafkaStorage.ensureFolder();
            System.out.println("STORAGE " + mode(KafkaStorage.data) + " " + Files.getOwner(KafkaStorage.data).getName());
            return;
        }
        if (args[0].equals("--work-probe")) {
            // a JVM that becomes the work part: nothing wrapped
            Shell.workPartOnly();
            System.out.println("WORK " + forChild(List.of("/usr/local/bin/mysql", "--version")));
            return;
        }
        Path base = Files.createTempDirectory("child-umask");
        try {
            command(base);
            running(base);
            parts();
            rcScript(base);
            sources();
            dataFolders(base);
        } finally {
            try (Stream<Path> s = Files.walk(base)) { s.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete()); }
        }
        System.out.println(failures == 0 ? "\nALL OK" : "\n" + failures + " CHECKS FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    static void command(Path base) throws Exception {
        System.out.println("== 1. The command a child gets ==");
        List<String> p = prefix();
        check("the prefix: /bin/sh -c 'umask 022 && unset PWD && exec \"$@\"' sh (" + p + ")",
                p.equals(List.of("/bin/sh", "-c", "umask 022 && unset PWD && exec \"$@\"", "sh")) && Shell.CHILD_UMASK.equals("022"));
        check("with PWD in the environment: the shell puts it back as it was, the value an argument",
                forChild(List.of("/bin/echo", "x"), Map.of("PWD", "/a b;$(id)")).equals(List.of("/bin/sh", "-c",
                        "umask 022 && export PWD=\"$0\" && exec \"$@\"", "/a b;$(id)", "/bin/echo", "x")));
        check("an absolute program behind it, its arguments as they are",
                forChild(List.of("/usr/sbin/service", "nginx", "status")).equals(wrapped("/usr/sbin/service", "nginx", "status")));
        check("a program by its name: found in the panel's PATH, by its absolute path",
                forChild(List.of("sh", "-c", "x")).equals(wrapped("/bin/sh", "-c", "x")));
        check("a program that is not there: left as it was (Java's own error follows)",
                forChild(List.of("no-such-program-x", "a")).equals(List.of("no-such-program-x", "a"))
                && forChild(List.of("/nonexistent/prog")).equals(List.of("/nonexistent/prog")));
        Path notRunnable = Files.writeString(base.resolve("not-runnable"), "#!/bin/sh\n");
        Files.setPosixFilePermissions(notRunnable, PosixFilePermissions.fromString("rw-r--r--"));
        check("a file that cannot run: left as it was", forChild(List.of(notRunnable.toString())).equals(List.of(notRunnable.toString())));
        List<String> once = forChild(List.of("/bin/echo", "x"));
        List<String> onceWithPwd = forChild(List.of("/bin/echo", "x"), Map.of("PWD", "/tmp"));
        check("a command started again: not wrapped twice", forChild(once).equals(once) && forChild(onceWithPwd, Map.of("PWD", "/tmp")).equals(onceWithPwd));
    }

    static String out(Shell.Result r) { return r.outputTrim(); }

    static void running(Path base) throws Exception {
        System.out.println("\n== 2. Running, from a JVM with umask 077 (the panel's) ==");
        String self = Shell.run(Duration.ofSeconds(10), "procstat", "-s", String.valueOf(ProcessHandle.current().pid())).outputTrim();
        check("this JVM runs with umask 077, as the panel (" + self.lines().reduce((a, b) -> b).orElse("") + ")", self.contains(" 077 "));
        check("Shell.run: 0022", out(Shell.run(Duration.ofSeconds(10), "/bin/sh", "-c", "umask")).equals("0022"));
        check("Shell.runShell: 0022", out(Shell.runShell(Duration.ofSeconds(10), "umask")).equals("0022"));
        Process p = Shell.start(new ProcessBuilder("sh", "-c", "umask").redirectErrorStream(true));
        String startOut = new String(p.getInputStream().readAllBytes()).trim();
        p.waitFor();
        check("Shell.start of a builder made elsewhere (\"sh\" by name): 0022 (" + startOut + ")", startOut.equals("0022"));
        List<Process> pipe = Shell.startPipeline(List.of(new ProcessBuilder("/bin/sh", "-c", "umask"), new ProcessBuilder("/bin/cat")));
        String pipeOut = new String(pipe.get(1).getInputStream().readAllBytes()).trim();
        for (Process x : pipe) x.waitFor();
        check("a pipeline: 0022 (" + pipeOut + ")", pipeOut.equals("0022"));
        check("an environment of its own, empty: 0022",
                out(Shell.runWithEnvironment(Duration.ofSeconds(10), Map.of(), "/bin/sh", "-c", "umask")).equals("0022"));
        check("as another user (RunAs, chroot -u nobody): 0022",
                out(RunAs.run(Duration.ofSeconds(15), "nobody", "nobody", "/bin/sh", "-c", "umask")).equals("0022"));
        Process same = Shell.start(new ProcessBuilder("/bin/sh", "-c", "echo $$"));
        String pid = new String(same.getInputStream().readAllBytes()).trim();
        same.waitFor();
        check("the program itself, the same process: its pid is the Process's (" + pid + " = " + same.pid() + ")", pid.equals(String.valueOf(same.pid())));
        List<String> tricky = List.of("a b", "$HOME", "\"q\"", "x;y", "*", "-n", "new\nline", "");
        List<String> cmd = new ArrayList<>(List.of("/usr/bin/printf", "%s|"));
        cmd.addAll(tricky);
        check("its arguments exactly as given (spaces, $, quotes, ;, *, -n, a newline, empty)",
                Shell.run(Duration.ofSeconds(10), cmd.toArray(new String[0])).output().equals(String.join("|", tricky) + "|"));
        check("its exit code: 7", Shell.run(Duration.ofSeconds(10), "/bin/sh", "-c", "exit 7").exitCode() == 7);
        check("its environment exactly as given, no PWD added (sh sets one)",
                Set.copyOf(Shell.runWithEnvironment(Duration.ofSeconds(10), Map.of("A", "1"), "/usr/bin/env").outputTrim().lines().toList())
                        .equals(Set.of("A=1")));
        check("  a PWD given kept as it was, even when it is not the folder (sh would set the folder)",
                Set.copyOf(Shell.runWithEnvironment(Duration.ofSeconds(10), Map.of("A", "1", "PWD", "/a b;$(id)"), "/usr/bin/env").outputTrim().lines().toList())
                        .equals(Set.of("A=1", "PWD=/a b;$(id)")));
        check("  as another user (RunAs): PATH and LANG only, as RunAs gives them",
                Set.copyOf(RunAs.run(Duration.ofSeconds(15), "nobody", "nobody", "/usr/bin/env").outputTrim().lines().toList())
                        .equals(Set.of("LANG=C.UTF-8", "PATH=" + RunAs.PATH)));
        boolean refused = false;
        try { Shell.start(new ProcessBuilder("no-such-program-x")); } catch (IOException e) { refused = e.getMessage().contains("Cannot run program"); }
        check("a program that is not there: Java's IOException, as before", refused
                && Shell.run(Duration.ofSeconds(10), "no-such-program-x").exitCode() == -2);
        Path mine = Files.writeString(base.resolve("written-by-java"), "x");
        check("what the panel writes itself: rw------- (" + mode(mine) + ")", mode(mine).equals("rw-------"));
        Path theirs = base.resolve("written-by-a-child");
        Shell.run(Duration.ofSeconds(10), "/usr/bin/touch", theirs.toString());
        check("what a child writes: rw-r--r--, as after a boot (" + mode(theirs) + ")", mode(theirs).equals("rw-r--r--"));
    }

    static void parts() throws Exception {
        System.out.println("\n== 3. The parts of the panel ==");
        check("runPanelPart: the panel's own umask, 0077",
                out(Shell.runPanelPart(Duration.ofSeconds(10), null, "/bin/sh", "-c", "umask")).equals("0077"));
        check("  with an environment of its own too: 0077",
                out(Shell.runPanelPart(Duration.ofSeconds(10), Map.of(), "/bin/sh", "-c", "umask")).equals("0077"));
        String java = System.getProperty("java.home") + "/bin/java";
        String w = out(Shell.runPanelPart(Duration.ofMinutes(2), null, java, "-cp", System.getProperty("java.class.path"),
                ChildUmaskTest.class.getName(), "--work-probe"));
        check("in the work part (no shell there): the command left as it was (" + w + ")", w.equals("WORK [/usr/local/bin/mysql, --version]"));
    }

    static void rcScript(Path base) throws Exception {
        System.out.println("\n== 4. The rc.d script ==");
        String fresh = RcService.scriptText("/home/panel/daemoxcp-web.jar");
        String log = ": ${daemoxcp_web_log:=";
        int logAt = fresh.indexOf(log), umaskAt = fresh.indexOf(RcService.UMASK_LINE);
        check("the template: the umask's line, 077, right after the log's, its comment above it",
                logAt > 0 && umaskAt > logAt && fresh.indexOf('\n', logAt) + 1 + RcService.UMASK_COMMENT.length() == umaskAt
                && RcService.UMASK_LINE.equals(": ${daemoxcp_web_umask:=\"077\"}"));
        String before = fresh.replace(RcService.UMASK_COMMENT + RcService.UMASK_LINE + "\n", "");
        check("a script of before, migrated: the same text as a new one", fresh.equals(RcService.withUmask(before)));
        check("  migrated again: nothing to do", RcService.withUmask(fresh) == null);
        check("  set by hand already (any daemoxcp_web_umask): left alone",
                RcService.withUmask(before.replace(log, ": ${daemoxcp_web_umask:=\"027\"}\n" + log)) == null);
        check("  not the panel's script: left alone", RcService.withUmask("#!/bin/sh\n# PROVIDE: other\n: ${daemoxcp_web_log:=\"x\"}\nrun_rc_command \"$1\"\n") == null);
        Path probe = Files.writeString(base.resolve("syntax.sh"), fresh);
        Shell.Result sn = Shell.run(Duration.ofSeconds(10), "/bin/sh", "-n", probe.toString());
        check("sh -n accepts the script", sn.success() && sn.outputTrim().isEmpty());

        Path saved = RcService.scriptFile, savedCopy = RcService.copyFile;
        try {
            Path script = base.resolve("daemoxcp_web"), copy = base.resolve("daemoxcp_web.rc.previous");
            RcService.scriptFile = script;
            RcService.copyFile = copy;
            Files.writeString(script, before);
            Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("r-xr-xr-x"));
            check("the migration of an installed script of before: changed", RcService.addUmask());
            check("  its text the new one, its mode kept (" + mode(script) + "), the one before kept as the copy",
                    Files.readString(script).equals(fresh) && mode(script).equals("r-xr-xr-x") && Files.readString(copy).equals(before));
            check("  at the next start: nothing", !RcService.addUmask());
            Files.delete(script);
            Path real = Files.writeString(base.resolve("real-script"), before);
            Files.createSymbolicLink(script, real);
            check("a link: left alone", !RcService.addUmask() && Files.readString(real).equals(before));
            Files.delete(script);
            Files.writeString(script, before);
            Files.setOwner(script, script.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName("nobody"));
            check("a file that is not root's: left alone", !RcService.addUmask() && Files.readString(script).equals(before));
        } finally {
            RcService.scriptFile = saved;
            RcService.copyFile = savedCopy;
        }
    }

    static void sources() throws Exception {
        System.out.println("\n== 5. In the sources ==");
        Path src = Path.of("src/main/java/org/daemoxcp/web");
        if (!Files.isDirectory(src)) { check("the sources are here (run from the folder with src/)", false); return; }
        List<String> starters = new ArrayList<>();
        try (Stream<Path> s = Files.walk(src)) {
            for (Path f : s.filter(x -> x.toString().endsWith(".java")).toList())
                if (!f.getFileName().toString().equals("Shell.java") && Files.readString(f).contains("Shell.runPanelPart("))
                    starters.add(f.getFileName().toString());
        }
        java.util.Collections.sort(starters);
        check("only PanelSeparation and WorkPart start a part of the panel with its umask (" + starters + ")",
                starters.equals(List.of("PanelSeparation.java", "WorkPart.java")));
        String start = Files.readString(src.resolve("RootPartStart.java"));
        check("every start adds the umask's line to the installed script", start.contains("RcService.ensureUmaskAtBoot();"));
    }

    static void dataFolders(Path base) throws Exception {
        System.out.println("\n== 6. The services' data folders (ServiceDataFolders) ==");
        var users = base.getFileSystem().getUserPrincipalLookupService();
        // The folders are told by their owners' names: without Kafka's or MySQL's user here there is nothing to own them.
        for (String u : List.of("kafka", "mysql")) {
            try {
                users.lookupPrincipalByName(u);
            } catch (java.nio.file.attribute.UserPrincipalNotFoundException e) {
                System.out.println("  SKIPPED the services' data folders: no " + u + " user on this machine (that service is not installed)");
                return;
            }
        }
        Path kafkaData = Files.createDirectories(base.resolve("db/kafka")), kafkaLogs = Files.createDirectories(base.resolve("log/kafka"));
        Path mysql = Files.createDirectories(base.resolve("db/mysql"));
        Path copy = Files.createDirectories(base.resolve("db/mysql.before-rollback-2026-11-29-111501"));
        for (Path p : List.of(kafkaData, kafkaLogs)) Files.setOwner(p, users.lookupPrincipalByName("kafka"));
        for (Path p : List.of(mysql, copy)) Files.setOwner(p, users.lookupPrincipalByName("mysql"));
        Files.setPosixFilePermissions(kafkaData, PosixFilePermissions.fromString("rwxrwxr-x"));
        for (Path p : List.of(kafkaLogs, mysql, copy)) Files.setPosixFilePermissions(p, PosixFilePermissions.fromString("rwxr-xr-x"));
        Path sk = ServiceDataFolders.kafkaData, sl = ServiceDataFolders.kafkaLogs, sm = ServiceDataFolders.mysqlData, ss = KafkaStorage.data;
        try {
            ServiceDataFolders.kafkaData = kafkaData;
            ServiceDataFolders.kafkaLogs = kafkaLogs;
            ServiceDataFolders.mysqlData = mysql;
            List<String> closed = ServiceDataFolders.apply();
            check("Kafka's topics and logs kafka's alone (" + mode(kafkaData) + ", " + mode(kafkaLogs) + ")",
                    mode(kafkaData).equals("rwx------") && mode(kafkaLogs).equals("rwx------"));
            check("MySQL's data and the copy rollback-panel.sh kept: mysql's and its group's (" + mode(mysql) + ", " + mode(copy) + ")",
                    mode(mysql).equals("rwxr-x---") && mode(copy).equals("rwxr-x---"));
            check("  said, the four of them", closed.size() == 4);
            check("  the next start: nothing", ServiceDataFolders.apply().isEmpty());
            Files.setPosixFilePermissions(mysql, PosixFilePermissions.fromString("rwxr-xr-x"));
            Files.setOwner(mysql, users.lookupPrincipalByName("root"));
            check("a folder that is not the service's: left alone", ServiceDataFolders.apply().isEmpty() && mode(mysql).equals("rwxr-xr-x"));
            Path elsewhere = Files.createDirectories(base.resolve("elsewhere"));
            Files.setOwner(elsewhere, users.lookupPrincipalByName("kafka"));
            Files.setPosixFilePermissions(elsewhere, PosixFilePermissions.fromString("rwxr-xr-x"));
            Path link = base.resolve("log/kafka-link");
            // Made by a child (umask 022): on FreeBSD a link has a mode of its own, from the umask, and one made in
            // this JVM (077) would be lrwx------, which would hide a repair that follows it.
            Shell.run(Duration.ofSeconds(10), "/bin/ln", "-s", elsewhere.toString(), link.toString());
            check("  (the link is there, lrwxr-xr-x: " + mode(link) + ")", Files.isSymbolicLink(link) && mode(link).equals("rwxr-xr-x"));
            ServiceDataFolders.kafkaLogs = link;
            ServiceDataFolders.apply();
            check("a link: left alone, and what it points to", mode(elsewhere).equals("rwxr-xr-x"));
            Path fresh = base.resolve("fresh-kafka");
            String java = System.getProperty("java.home") + "/bin/java";
            String storage = out(Shell.runPanelPart(Duration.ofMinutes(2), null, "/bin/sh", "-c", "umask 022 && exec \"$0\" \"$@\"", java,
                    "-cp", System.getProperty("java.class.path"), ChildUmaskTest.class.getName(), "--storage-probe", fresh.toString()));
            check("KafkaStorage makes a missing folder kafka's alone, even from a JVM with umask 022 (" + storage + ")",
                    storage.equals("STORAGE rwx------ kafka"));
        } finally {
            ServiceDataFolders.kafkaData = sk; ServiceDataFolders.kafkaLogs = sl; ServiceDataFolders.mysqlData = sm; KafkaStorage.data = ss;
        }
        String kafka = new org.daemoxcp.web.scripts.KafkaScript().getScriptContent();
        int chown = kafka.indexOf("-execdir chown -h -- kafka:kafka {} + 2>/dev/null || true"), close = kafka.indexOf("chmod 700 \"${KAFKA_DATA}\" \"${KAFKA_LOG}\"");
        check("Kafka's installer closes its folders after giving them to kafka", chown > 0 && close > chown);
        String mysqlScript = new org.daemoxcp.web.scripts.MysqlScript().getScriptContent();
        int init = mysqlScript.indexOf("--initialize-insecure"), closeMysql = mysqlScript.indexOf("chmod 750 /var/db/mysql");
        check("MySQL's installer closes its data folder after initialising it", init > 0 && closeMysql > init);
        check("every start closes them", Files.readString(Path.of("src/main/java/org/daemoxcp/web/RootPartStart.java")).contains("ServiceDataFolders.ensureAtBoot();"));
    }
}
