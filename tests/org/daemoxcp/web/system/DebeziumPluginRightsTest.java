package org.daemoxcp.web.system;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * Debezium's plugin readable by Kafka Connect again (DebeziumPluginRights, 30/11/2026).
 *
 *  1. the plugin as the installer left it under umask 077 (folders 0700, a file 0600, another writable by all): every
 *     folder and file of root's readable, folders enterable, a program still a program, nobody else writing;
 *  2. the second start: nothing to change, nothing said;
 *  3. what is not the plugin's to change: a link (and the file it points to), a file with another name somewhere, a
 *     file of another user's, all left as they were;
 *  4. no plugin at all (Kafka not installed): nothing looked at, not even Kafka's shared folder;
 *  5. Kafka Connect: restarted only when it is running, with the Kafka turn, never behind another operation's back,
 *     and waited for until it answers again; a restart that fails, or a Connect that does not answer, is said;
 *  6. in the sources: the installer gives the rights itself, whatever the umask, and every start repairs before
 *     KafkaAuth takes the Kafka turn and before it looks at Connect.
 *
 * On the VM, as root (the rights it gives are root's files'):
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.DebeziumPluginRightsTest
 */
public class DebeziumPluginRightsTest {

    private static int failures = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failures++;
    }

    static String mode(Path p) throws Exception {
        return PosixFilePermissions.toString(Files.getPosixFilePermissions(p, LinkOption.NOFOLLOW_LINKS));
    }

    static void set(Path p, String mode) throws Exception {
        Files.setPosixFilePermissions(p, PosixFilePermissions.fromString(mode));
    }

    static boolean running, restartWorks;
    static int answersAfter, probes;
    static final List<String> did = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        if (!"root".equals(System.getProperty("user.name"))) {
            System.out.println("needs root (on the VM): the rights it gives are root's files'");
            System.exit(1);
        }
        Path base = Files.createTempDirectory("debezium-rights");
        Path sShare = DebeziumPluginRights.share, sPlugins = DebeziumPluginRights.plugins;
        var sRunning = DebeziumPluginRights.running; var sRestart = DebeziumPluginRights.restart; Duration sPause = DebeziumPluginRights.pause;
        var sListens = DebeziumPluginRights.listens; Duration sAnswer = DebeziumPluginRights.answerWithin;
        try {
            Path share = base.resolve("share/kafka"), plugins = share.resolve("plugins"), debezium = plugins.resolve("debezium");
            Path conn = debezium.resolve("debezium-connector-mysql");
            Files.createDirectories(conn);
            DebeziumPluginRights.share = share;
            DebeziumPluginRights.plugins = plugins;
            Path jar = Files.writeString(conn.resolve("debezium-core.jar"), "jar");
            Path readme = Files.writeString(conn.resolve("README.md"), "readme");
            Path tool = Files.writeString(conn.resolve("tool.sh"), "#!/bin/sh\n");
            Path outside = Files.writeString(base.resolve("root-secret"), "secret");
            Path link = Files.createSymbolicLink(conn.resolve("link-to-secret"), outside);
            Path twoNames = Files.writeString(conn.resolve("two-names.jar"), "x");
            Files.createLink(base.resolve("other-name"), twoNames);
            Path others = Files.writeString(conn.resolve("someone-elses.jar"), "y");
            Files.setOwner(others, others.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName("nobody"));

            System.out.println("== 1. The plugin as the installer left it under umask 077 ==");
            set(share, "rwx------"); set(plugins, "rwx------"); set(debezium, "rwx------"); set(conn, "rwx------");
            set(jar, "rw-------"); set(readme, "rw-rw-rw-"); set(tool, "rwx------");
            set(outside, "rw-------"); set(twoNames, "rw-------"); set(others, "rw-------");
            List<Path> fixed = DebeziumPluginRights.repair();
            check("Kafka's shared folder, plugins/, debezium/ and the plugin's folder: rwxr-xr-x (" + mode(share) + " "
                    + mode(plugins) + " " + mode(debezium) + " " + mode(conn) + ")",
                    mode(share).equals("rwxr-xr-x") && mode(plugins).equals("rwxr-xr-x") && mode(debezium).equals("rwxr-xr-x")
                    && mode(conn).equals("rwxr-xr-x"));
            check("  a jar 0600 becomes rw-r--r-- (" + mode(jar) + ")", mode(jar).equals("rw-r--r--"));
            check("  a file writable by all: nobody but root writes it (" + mode(readme) + ")", mode(readme).equals("rw-r--r--"));
            check("  a program stays one, for everyone (" + mode(tool) + ")", mode(tool).equals("rwxr-xr-x"));
            check("  what changed is said: 7 folders and files (" + fixed.size() + ")", fixed.size() == 7);

            System.out.println("\n== 2. The second start ==");
            check("nothing to change, nothing said", DebeziumPluginRights.repair().isEmpty());

            System.out.println("\n== 3. What is not the plugin's to change ==");
            check("a link left alone, and the file it points to: still rw------- (" + mode(outside) + ")",
                    mode(outside).equals("rw-------") && Files.isSymbolicLink(link));
            check("a file with another name somewhere: rw------- (" + mode(twoNames) + ")", mode(twoNames).equals("rw-------"));
            check("a file of another user's: rw------- (" + mode(others) + ")", mode(others).equals("rw-------"));

            System.out.println("\n== 4. No plugin at all ==");
            Path bare = base.resolve("bare/kafka");
            Files.createDirectories(bare.resolve("plugins"));
            set(bare, "rwx------");
            DebeziumPluginRights.share = bare;
            DebeziumPluginRights.plugins = bare.resolve("plugins");
            check("no debezium/: nothing done, Kafka's folder not even looked at (" + mode(bare) + ")",
                    DebeziumPluginRights.repair().isEmpty() && mode(bare).equals("rwx------"));

            System.out.println("\n== 5. Kafka Connect ==");
            DebeziumPluginRights.running = () -> { did.add("look"); return running; };
            DebeziumPluginRights.restart = () -> { did.add("restart"); return restartWorks; };
            DebeziumPluginRights.listens = () -> { did.add("probe"); return ++probes > answersAfter; };
            DebeziumPluginRights.pause = Duration.ofMillis(1);
            DebeziumPluginRights.answerWithin = Duration.ofMillis(300);
            running = false; restartWorks = true; answersAfter = 3; probes = 0; did.clear();
            check("not running: left alone (it reads the plugin when it starts)", DebeziumPluginRights.connectAfterRepair() == null
                    && !did.contains("restart"));
            running = true; probes = 0; did.clear();
            String r = DebeziumPluginRights.connectAfterRepair();
            check("running: restarted once, waited for until it answers (3 probes refused), and said (" + r + ")",
                    r != null && r.startsWith("DONE") && did.stream().filter("restart"::equals).count() == 1
                    && did.stream().filter("probe"::equals).count() == 4 && did.indexOf("probe") > did.indexOf("restart")
                    && KafkaOperation.holder() == null);
            answersAfter = Integer.MAX_VALUE; probes = 0; did.clear();
            r = DebeziumPluginRights.connectAfterRepair();
            check("restarted but never answering: said, not DONE (" + r + ")", r != null && !r.startsWith("DONE") && r.contains("NOT answering")
                    && KafkaOperation.holder() == null);
            answersAfter = 0;
            restartWorks = false; did.clear();
            r = DebeziumPluginRights.connectAfterRepair();
            check("a restart that fails: said (" + r + ")", r != null && r.contains("NOT restarted") && r.contains("failed"));
            restartWorks = true;
            String other = "test-other-operation";
            KafkaOperation.take(other, "another operation");
            try {
                did.clear();
                r = DebeziumPluginRights.connectAfterRepair();
                check("the Kafka turn held by another operation: not restarted behind its back, said (" + r + ")",
                        r != null && r.contains("kept the turn") && !did.contains("restart"));
            } finally {
                KafkaOperation.release(other);
            }

            System.out.println("\n== 6. In the sources ==");
            Path src = Path.of("src/main/java/org/daemoxcp/web");
            if (!Files.isDirectory(src)) {
                check("the sources are here (run from the folder with src/)", false);
            } else {
                String script = new org.daemoxcp.web.scripts.KafkaScript().getScriptContent();
                int unpacked = script.indexOf("mv \"${WORK}/new\" \"${DEBEZIUM_DIR}/debezium-connector-mysql\"");
                int rights = script.indexOf("chmod -R u=rwX,go=rX \"${DEBEZIUM_DIR}\"");
                check("the installer gives the plugin its rights after unpacking it, whatever the umask",
                        unpacked > 0 && rights > unpacked && script.contains("chmod 755 /usr/local/share/kafka /usr/local/share/kafka/plugins")
                        && !script.contains("chmod -R go-w \"${DEBEZIUM_DIR}\""));
                String start = Files.readString(src.resolve("RootPartStart.java"));
                int repair = start.indexOf("DebeziumPluginRights.ensureAtBoot();");
                int auth = start.indexOf("KafkaAuth.startAtBoot(");
                int connect = start.indexOf("KafkaConnectAtBoot.startAtBoot();");
                check("every start repairs, before KafkaAuth takes the Kafka turn and before it looks at Connect",
                        repair > 0 && auth > repair && connect > repair);
                String code = Files.readString(src.resolve("system/DebeziumPluginRights.java"));
                String boot = code.substring(code.indexOf("public static void ensureAtBoot()"), code.indexOf("static List<Path> repair()"));
                check("  the restart in the start itself, not in a thread of its own", !boot.contains("new Thread(") && boot.contains("connectAfterRepair()"));
            }
        } finally {
            DebeziumPluginRights.share = sShare; DebeziumPluginRights.plugins = sPlugins;
            DebeziumPluginRights.running = sRunning; DebeziumPluginRights.restart = sRestart; DebeziumPluginRights.pause = sPause;
            DebeziumPluginRights.listens = sListens; DebeziumPluginRights.answerWithin = sAnswer;
            try (Stream<Path> s = Files.walk(base)) { s.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete()); }
        }
        System.out.println(failures == 0 ? "\nALL OK" : "\n" + failures + " CHECKS FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}
