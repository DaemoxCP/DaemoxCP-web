package org.daemoxcp.web.handlers.kafka;

import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.KafkaConnect;
import org.daemoxcp.web.system.RunAs;
import org.daemoxcp.web.util.Shell;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Root and the kafka user on the same machine (security review 01/12/2026, F18, F27, F28, F40, F45, F67, F86).
 *
 * <ol>
 *   <li>The Kafka page's diagnostics: the logs in kafka's folders read as kafka, Kafka Connect's in /var/log by root
 *       without following a link, each at most 32 KB (F18). On the VM: links planted in /var/log/kafka and /var/db/kafka
 *       to a file only root reads give nothing; a file without line ends is not read whole.</li>
 *   <li>The installation script (F28, F67): its as_kafka, run for real, is the kafka user with nothing of root's
 *       environment; Kafka's format run through it writes in a folder of kafka's, and a link planted at
 *       meta.properties.tmp does not make it write a file of root's; the chown of kafka's folders with -execdir.</li>
 *   <li>pf's rule for Kafka's ports (F27, F40, F86), live on the VM: it is loaded; with Kafka Connect stopped, a listener
 *       of another user on 8083 gets no connection and no password, the same listener as kafka gets it. Kafka Connect
 *       is started again at the end.</li>
 *   <li>The sources.</li>
 * </ol>
 * F45 (no MySQL password in clear in Connect's configuration) is KafkaAuthTest's.
 *
 * Run it as root on the VM, Kafka installed, from an empty directory with src/ linked (crltw.zsh does it):
 *   java -cp tests:daemoxcp-web.jar org.daemoxcp.web.handlers.kafka.KafkaLocalTest
 */
public class KafkaLocalTest {

    static int failures = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failures++;
    }

    static final String SECRET = "SECRET-ROOT-ONLY-F18";

    public static void main(String[] args) throws Exception {
        I18n.setCurrent("en");
        boolean vm = "root".equals(System.getProperty("user.name")) && Files.isDirectory(Path.of("/var/log/kafka"), LinkOption.NOFOLLOW_LINKS)
                && Shell.run(Duration.ofSeconds(10), "id", "kafka").success();
        Path t = vm ? Files.createTempDirectory(Path.of("/var/tmp"), "klt.") : Files.createTempDirectory("klt.");
        try {
            Files.setPosixFilePermissions(t, PosixFilePermissions.fromString("rwx--x--x"));
            rootTail(t);
            if (vm) {
                logs(t);
                script(t);
                pfLive();
            } else {
                System.out.println("\n  (not root on a machine with Kafka: the rest is checked on the VM)");
            }
            sources();
        } finally {
            try (var s = Files.walk(t)) {
                s.sorted(java.util.Comparator.reverseOrder()).forEach(p -> { try { Files.delete(p); } catch (IOException ignored) { } });
            }
        }
        System.out.println(failures == 0 ? "\nALL OK" : "\n" + failures + " CHECKS FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    static void rootTail(Path t) throws Exception {
        System.out.println("== 1a. A log of root's folder, read by root ==");
        Path lines = t.resolve("lines.log");
        StringBuilder b = new StringBuilder();
        for (int i = 1; i <= 100; i++) b.append("line ").append(i).append('\n');
        Files.writeString(lines, b);
        String tail = KafkaServices.rootLogTail(lines, 40);
        check("the last 40 lines: line 61 .. line 100", tail != null && tail.startsWith("line 61\n") && tail.endsWith("line 100")
                && tail.split("\n").length == 40);
        Path secret = t.resolve("secret");
        Files.writeString(secret, SECRET + "\n");
        Path link = t.resolve("link.log");
        Files.createSymbolicLink(link, secret);
        check("  a link: not read (null)", KafkaServices.rootLogTail(link, 40) == null);
        Path big = t.resolve("big.log");
        Files.writeString(big, "A".repeat(200_000));
        String bigTail = KafkaServices.rootLogTail(big, 40);
        check("  a file without line ends: at most " + KafkaServices.LOG_TAIL_BYTES + " bytes (" + (bigTail == null ? -1 : bigTail.length()) + ")",
                bigTail != null && bigTail.length() <= KafkaServices.LOG_TAIL_BYTES);
        check("  none: null", KafkaServices.rootLogTail(t.resolve("none.log"), 40) == null);
    }

    static UserPrincipal user(String name) throws IOException {
        return Path.of("/").getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName(name);
    }

    static void logs(Path t) throws Exception {
        System.out.println("\n== 1b. The diagnostics on the VM: links in kafka's folders ==");
        Path secret = t.resolve("root-only");
        Files.writeString(secret, "one\n" + SECRET + "\n");
        Files.setPosixFilePermissions(secret, PosixFilePermissions.fromString("rw-------"));
        // Newer than Kafka's own logs, so that the diagnostics' five newest are these (ls -t follows the links).
        FileTime future = FileTime.fromMillis(System.currentTimeMillis() + 3_600_000);
        Files.setLastModifiedTime(secret, future);
        List<Path> planted = List.of(Path.of("/var/log/kafka/zz-f18-link.log"), Path.of("/var/db/kafka/zz-f18-link.out"),
                Path.of("/var/log/kafka/zz-f18-big.log"));
        try {
            Files.createSymbolicLink(planted.get(0), secret);
            Files.createSymbolicLink(planted.get(1), secret);
            Files.writeString(planted.get(2), "B".repeat(200_000));
            Files.setOwner(planted.get(2), user("kafka"));
            Files.setLastModifiedTime(planted.get(2), future);
            String out = KafkaServices.collectKafkaLogs();
            check("a link in /var/log/kafka and one in /var/db/kafka to a file only root reads: nothing of it in the answer",
                    !out.contains(SECRET));
            check("  the kafka user's own big file is there (the five newest were read)", out.contains("zz-f18-big.log"));
            int run = 0, longest = 0;
            for (char c : out.toCharArray()) { run = c == 'B' ? run + 1 : 0; longest = Math.max(longest, run); }
            check("  without line ends: at most " + KafkaServices.LOG_TAIL_BYTES + " bytes of it (" + longest + ")",
                    longest > 0 && longest <= KafkaServices.LOG_TAIL_BYTES);
            check("  the header and Kafka Connect's syslog part as before", out.startsWith(I18n.tr("server.kafka.logs.header"))
                    && out.contains("===== Kafka Connect (syslog) ====="));
        } finally {
            for (Path p : planted) Files.deleteIfExists(p);
        }
    }

    /** The as_kafka function of the installation script, as it is written there. */
    static String asKafka() {
        String s = new org.daemoxcp.web.scripts.KafkaScript().getScriptContent();
        int a = s.indexOf("as_kafka() {");
        int end = a < 0 ? -1 : s.indexOf("}\n", a);
        return a < 0 || end < 0 ? "" : s.substring(a, end + 2);
    }

    static Shell.Result sh(Duration d, String script, Map<String, String> env) {
        return Shell.runWithEnvironment(d, env, "/bin/sh", "-c", script);
    }

    static void script(Path t) throws Exception {
        System.out.println("\n== 2. The installation script's as_kafka, run for real ==");
        String fn = asKafka();
        check("the script defines as_kafka", fn.startsWith("as_kafka() {") && fn.contains("/usr/sbin/chroot -u kafka -g kafka -G kafka /"));
        // A library that is there (libc, loaded anyway): the shell of the test starts with it; as_kafka must not pass it on.
        Map<String, String> rootsEnv = Map.of("PATH", RunAs.PATH, "LD_PRELOAD", "/lib/libc.so.7", "LD_LIBRARY_PATH", "/nonexistent-f67",
                "SECRET_VAR", "x");
        Shell.Result who = sh(Duration.ofSeconds(20), fn + "\nas_kafka /usr/bin/id -un; as_kafka /usr/bin/id -Gn; as_kafka /usr/bin/env", rootsEnv);
        String[] l = who.outputTrim().split("\n");
        check("it is the kafka user, with only its group: " + (l.length > 1 ? l[0] + " / " + l[1] : who.outputTrim()),
                who.success() && l.length > 2 && l[0].equals("kafka") && l[1].equals("kafka"));
        check("  nothing of root's environment reaches it (LD_PRELOAD, other variables), Kafka's LOG_DIR and HOME do",
                !who.outputTrim().contains("LD_PRELOAD") && !who.outputTrim().contains("SECRET_VAR")
                        && who.outputTrim().contains("LOG_DIR=/var/log/kafka") && who.outputTrim().contains("HOME=/usr/local/kafka")
                        && !who.outputTrim().contains("LD_LIBRARY_PATH"));

        // Kafka's format through it, on a folder of kafka's with a configuration of the test's.
        Path data = Files.createDirectory(t.resolve("data"));
        Files.setOwner(data, user("kafka"));
        Files.setPosixFilePermissions(data, PosixFilePermissions.fromString("rwx------"));
        Path cfg = t.resolve("server.properties");
        Files.writeString(cfg, "process.roles=broker,controller\nnode.id=1\ncontroller.quorum.bootstrap.servers=127.0.0.1:19093\n"
                + "controller.listener.names=CONTROLLER\nlisteners=PLAINTEXT://127.0.0.1:19092,CONTROLLER://127.0.0.1:19093\n"
                + "inter.broker.listener.name=PLAINTEXT\nlistener.security.protocol.map=PLAINTEXT:PLAINTEXT,CONTROLLER:PLAINTEXT\n"
                + "log.dirs=" + data + "\n");
        Files.setPosixFilePermissions(cfg, PosixFilePermissions.fromString("rw-r--r--"));
        String bin = "/usr/local/share/java/kafka/bin";
        Shell.Result id = sh(Duration.ofMinutes(2), fn + "\nas_kafka " + bin + "/kafka-storage.sh random-uuid", Map.of("PATH", RunAs.PATH));
        String cluster = id.outputTrim().lines().reduce((a, b) -> b).orElse("");
        check("kafka-storage.sh random-uuid through it: " + cluster, id.success() && cluster.matches("[A-Za-z0-9_-]{16,32}"));
        Shell.Result format = sh(Duration.ofMinutes(3), fn + "\nas_kafka " + bin + "/kafka-storage.sh format --standalone -t " + cluster
                + " -c " + cfg, Map.of("PATH", RunAs.PATH));
        Path meta = data.resolve("meta.properties");
        check("format through it: meta.properties written, kafka's: " + (Files.exists(meta) ? Files.getOwner(meta, LinkOption.NOFOLLOW_LINKS).getName() : "none"),
                format.success() && Files.isRegularFile(meta, LinkOption.NOFOLLOW_LINKS)
                        && Files.getOwner(meta, LinkOption.NOFOLLOW_LINKS).getName().equals("kafka"));

        // F67: a link at meta.properties.tmp to a file of root's, as the kafka user could plant it.
        Path victim = t.resolve("root-file");
        Files.writeString(victim, "root's content\n");
        Files.setPosixFilePermissions(victim, PosixFilePermissions.fromString("rw-------"));
        try (var s = Files.walk(data)) {
            s.sorted(java.util.Comparator.reverseOrder()).filter(p -> !p.equals(data)).forEach(p -> { try { Files.delete(p); } catch (IOException ignored) { } });
        }
        Files.createSymbolicLink(data.resolve("meta.properties.tmp"), victim);
        sh(Duration.ofMinutes(3), fn + "\nas_kafka " + bin + "/kafka-storage.sh format --standalone -t " + cluster + " -c " + cfg,
                Map.of("PATH", RunAs.PATH));
        check("a link planted at meta.properties.tmp: the file of root's it points to is untouched",
                Files.readString(victim).equals("root's content\n") && Files.getOwner(victim).getName().equals("root"));

        // The chown of kafka's folders: -execdir, links not followed, a file of root's with two names not taken.
        Path tree = Files.createDirectories(t.resolve("tree/inner"));
        Files.writeString(tree.resolve("file"), "x");
        Path rootFile = t.resolve("root-file-2");
        Files.writeString(rootFile, "y");
        Files.createSymbolicLink(tree.resolve("link"), rootFile);
        // Run from a folder holding a file of root's named like the starting point: FreeBSD's find runs -execdir for a
        // starting point in the current folder (measured), so without -mindepth 1 that file became kafka's.
        Path elsewhere = Files.createDirectories(t.resolve("elsewhere"));
        Files.writeString(elsewhere.resolve("tree"), "root's decoy\n");
        Shell.Result chown = sh(Duration.ofSeconds(30), "cd " + elsewhere + " && chown -h -- kafka:kafka " + t.resolve("tree")
                + " && find " + t.resolve("tree") + " -mindepth 1 '(' -type d -o -type l -o '(' -type f -links 1 ')' ')'"
                + " -execdir chown -h -- kafka:kafka {} +", Map.of("PATH", RunAs.PATH));
        check("the script's two lines (the folder by its path, then find -mindepth 1 -execdir chown -h) work on FreeBSD: "
                + chown.outputTrim(),
                chown.success() && Files.getOwner(tree.resolve("file"), LinkOption.NOFOLLOW_LINKS).getName().equals("kafka")
                        && Files.getOwner(tree, LinkOption.NOFOLLOW_LINKS).getName().equals("kafka")
                        && Files.getOwner(t.resolve("tree"), LinkOption.NOFOLLOW_LINKS).getName().equals("kafka"));
        check("  a file of root's named like the folder, in the folder the chown ran from: still root's",
                Files.getOwner(elsewhere.resolve("tree"), LinkOption.NOFOLLOW_LINKS).getName().equals("root"));
        check("  a link to a file of root's: the link becomes kafka's, the file stays root's",
                Files.getOwner(tree.resolve("link"), LinkOption.NOFOLLOW_LINKS).getName().equals("kafka")
                        && Files.getOwner(rootFile).getName().equals("root"));
    }

    static boolean refused(int port) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", port), 3000);
            return false;
        } catch (IOException e) {
            return true;
        }
    }

    /** A listener on 127.0.0.1:port as this user (nc -l), what it receives in its output. */
    static Process listener(String userName, int port, Path out) throws IOException {
        List<String> argv = new ArrayList<>(RunAs.argv(userName, userName.equals("nobody") ? "nobody" : userName,
                List.of("/usr/bin/nc", "-l", "127.0.0.1", String.valueOf(port))));
        ProcessBuilder pb = new ProcessBuilder(argv).redirectErrorStream(true).redirectOutput(out.toFile());
        pb.environment().clear();
        pb.environment().putAll(RunAs.environment());
        return pb.start();
    }

    static String listenerOf(int port) {
        for (String line : Shell.run(Duration.ofSeconds(15), "sockstat", "-4l", "-p", String.valueOf(port)).outputTrim().split("\n")) {
            String[] f = line.trim().split("\\s+");
            if (f.length >= 6 && !"USER".equals(f[0]) && f[5].endsWith(":" + port)) return f[0];
        }
        return null;
    }

    static boolean waitListener(int port, String user) throws InterruptedException {
        for (int i = 0; i < 50; i++) {
            if (user.equals(listenerOf(port))) return true;
            Thread.sleep(200);
        }
        return false;
    }

    static void pfLive() throws Exception {
        System.out.println("\n== 3. pf's rule for Kafka's ports, live ==");
        String uid = Shell.run(Duration.ofSeconds(10), "id", "-u", "kafka").outputTrim();
        String rules = Shell.run(Duration.ofSeconds(15), "/sbin/pfctl", "-sr").outputTrim();
        boolean loaded = rules.lines().anyMatch(r -> r.contains("port = 8083") && r.contains("user != " + uid))
                && rules.lines().anyMatch(r -> r.contains("port = 9092") && r.contains("user != " + uid))
                && rules.lines().anyMatch(r -> r.contains("port = 9093") && r.contains("user != " + uid));
        check("the rule is in pf now, for 8083, 9092 and 9093, kafka's uid " + uid, loaded);
        if (!loaded) {
            System.out.println(rules);
            return;
        }
        // Running before is read from who listens on 8083, not from the panel's call: that needs the panel's REST password,
        // which a test's JVM may not have, and a Connect taken for down was left stopped after the test (05/12/2026).
        boolean connectWasUp = "kafka".equals(listenerOf(8083));
        System.out.println("  (Kafka Connect " + (connectWasUp ? "running before the test: started again at its end" : "not running before the test") + ")");
        Path t = Files.createTempDirectory(Path.of("/var/tmp"), "kpf.");
        Files.setPosixFilePermissions(t, PosixFilePermissions.fromString("rwx-wx-wx"));
        Process nobody = null, kafka = null;
        try {
            Shell.run(Duration.ofMinutes(2), "/usr/sbin/service", "kafka_connect", "stop");
            for (int i = 0; i < 50 && listenerOf(8083) != null; i++) Thread.sleep(200);
            check("Kafka Connect stopped: 8083 free", listenerOf(8083) == null);
            Path heard = t.resolve("nobody.out");
            Files.createFile(heard);
            Files.setPosixFilePermissions(heard, PosixFilePermissions.fromString("rw-rw-rw-"));
            nobody = listener("nobody", 8083, heard);
            check("another user (nobody) takes 8083", waitListener(8083, "nobody"));
            check("  a connection to it: refused by pf", refused(8083));
            KafkaConnect.Reply r = KafkaConnect.get("/connectors");
            Thread.sleep(500);
            check("  the panel's call to Connect: no answer (" + r.status() + "), and the listener received nothing",
                    !r.answered() && Files.size(heard) == 0);
            nobody.destroy();
            nobody.waitFor();
            nobody = null;
            for (int i = 0; i < 50 && listenerOf(8083) != null; i++) Thread.sleep(200);
            Path kafkaHeard = t.resolve("kafka.out");
            Files.createFile(kafkaHeard);
            Files.setPosixFilePermissions(kafkaHeard, PosixFilePermissions.fromString("rw-rw-rw-"));
            kafka = listener("kafka", 8083, kafkaHeard);
            check("the same listener as kafka", waitListener(8083, "kafka"));
            check("  a connection to it gets through: the rule looks at who listens, not at the port alone", !refused(8083));
        } finally {
            if (nobody != null) { nobody.destroy(); nobody.waitFor(); }
            if (kafka != null) { kafka.destroy(); kafka.waitFor(); }
            for (int i = 0; i < 50 && listenerOf(8083) != null && !"kafka".equals(listenerOf(8083)); i++) Thread.sleep(200);
            if (connectWasUp) {
                Shell.run(Duration.ofMinutes(2), "/usr/sbin/service", "kafka_connect", "start");
                boolean up = false;
                for (int i = 0; i < 60 && !(up = KafkaConnect.get("/").answered() && "kafka".equals(listenerOf(8083))); i++) Thread.sleep(3000);
                check("Kafka Connect started again: kafka listens on 8083 and the panel's call gets an answer", up);
            }
        }
    }

    static void sources() throws Exception {
        System.out.println("\n== 4. The sources ==");
        String services = Files.readString(Path.of("src/main/java/org/daemoxcp/web/handlers/kafka/KafkaServices.java"));
        int a = services.indexOf("static String collectKafkaLogs()"), z = services.indexOf("static String rootLogTail(");
        String collect = a > 0 && z > a ? services.substring(a, z) : "";
        check("the diagnostics read kafka's folders as kafka, Connect's log without links, with a cap",
                collect.contains("RunAs.run(") && collect.contains("\"kafka\", \"kafka\"") && collect.contains("rootLogTail(CONNECT_LOG, 40)")
                        && collect.contains("KAFKA_LOG_TAILS,") && collect.contains("String.valueOf(LOG_TAIL_BYTES)")
                        && services.contains("tail -c \\\"$1\\\" \\\"$f\\\" | tail -n 40") && !collect.contains("executeCommandWithOutput(cmd)"));
        String script = new org.daemoxcp.web.scripts.KafkaScript().getScriptContent();
        check("the script: no -exec chown in kafka's folders, -execdir instead", !script.contains("-exec chown")
                && script.split("-execdir chown -h -- kafka:kafka \\{\\} \\+", -1).length == 2);
        check("the script: the three folders by their path, then find -mindepth 1 for what is inside them",
                script.contains("chown -h -- kafka:kafka \"${KAFKA_DATA}\" \"${KAFKA_LOG}\" /var/run/kafka\n")
                        && script.contains("find \"${KAFKA_DATA}\" \"${KAFKA_LOG}\" /var/run/kafka -mindepth 1 '('"));
        check("  the format and the emptying as kafka", script.contains("as_kafka ${KAFKA_BIN}/kafka-storage.sh format --standalone")
                && script.contains("CLUSTER_ID=\"$(as_kafka ${KAFKA_BIN}/kafka-storage.sh random-uuid)\"")
                && script.contains("as_kafka /usr/bin/find \"${KAFKA_DATA:?}\" -mindepth 1 -delete") && !script.contains("rm -rf \"${KAFKA_DATA"));
        check("  meta.properties read as kafka in the checks", script.contains("as_kafka grep -q '^version=1' \"${KAFKA_DATA}/meta.properties\""));
        check("  as_kafka keeps nothing of root's environment, before and after the drop",
                script.contains("/usr/bin/env -i PATH=/sbin:/bin:/usr/sbin:/usr/bin LANG=C.UTF-8 /usr/sbin/chroot -u kafka -g kafka -G kafka /"));
        String auth = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/KafkaAuth.java"));
        check("KafkaAuth.ensure puts pf's rule in place first", auth.indexOf("org.daemoxcp.web.security.PfPolicy.ensure();")
                > auth.indexOf("public static synchronized boolean ensure()") && auth.indexOf("org.daemoxcp.web.security.PfPolicy.ensure();")
                < auth.indexOf("return turnOn(whole);"));
    }
}
