package org.daemoxcp.web.system;

import org.daemoxcp.web.util.Shell;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Kafka uninstalled (KafkaUninstall), on a simulated FreeBSD in a temporary folder: no package, no service, no file of
 * the real machine is touched.
 *
 * <ol>
 *   <li>Which dependency goes with kafka: only bash installed automatically and needed by kafka alone.</li>
 *   <li>/etc/hosts: exactly the lines the installation noted, once each; a line that was there before stays.</li>
 *   <li>The whole uninstall: the services stopped, the settings, the packages unlocked and removed, the folders, the
 *       hosts lines and their note, the user and group; what is not the installation's stays.</li>
 *   <li>A package that does not go: nothing more is removed; Kafka Connect that does not answer.</li>
 *   <li>Nothing real is reached: Kafka Connect, MySQL and the kafka user's processes only through Live, replaced here.</li>
 *   <li>The installation and the uninstall agree: the note's path, the folders.</li>
 * </ol>
 *
 *   (D=$(mktemp -d) && mkdir $D/database && ln -s $PWD/src $D/src && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.system.KafkaUninstallTest)
 */
public class KafkaUninstallTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    /** A FreeBSD that answers the commands of the uninstall, and records them. */
    static final class FakeBsd implements KafkaUninstall.Runner {
        final Path root;
        boolean kafkaInstalled = true, bashInstalled = true, bashAutomatic = true, deleteFails = false;
        String bashNeededBy = "kafka";
        final List<String> commands = new ArrayList<>();

        FakeBsd(Path root) { this.root = root; }

        public Shell.Result run(Duration timeout, String... cmd) {
            String c = String.join(" ", cmd);
            commands.add(c);
            int exit = 0;
            String out = "";
            try {
                if (c.equals("pkg info -e kafka")) exit = kafkaInstalled ? 0 : 1;
                else if (c.equals("pkg info -e bash")) exit = bashInstalled ? 0 : 1;
                else if (c.equals("pkg query %a bash")) out = bashAutomatic ? "1" : "0";
                else if (c.equals("pkg query %rn bash")) out = bashNeededBy;
                else if (c.startsWith("pkg delete -y")) {
                    if (deleteFails) exit = 1;
                    else { kafkaInstalled = false; if (c.contains(" bash")) bashInstalled = false; }
                } else if (c.startsWith("rm -rf ")) {
                    Path p = Path.of(cmd[2]);
                    if (!p.startsWith(root)) throw new IllegalStateException("outside the test's root: " + p);
                    if (Files.exists(p)) try (var w = Files.walk(p)) { w.sorted(java.util.Comparator.reverseOrder()).forEach(x -> x.toFile().delete()); }
                } else if (c.startsWith("rmdir ")) {
                    Path p = Path.of(cmd[1]);
                    if (!p.startsWith(root)) throw new IllegalStateException("outside the test's root: " + p);
                    try (var l = Files.list(p)) { if (l.findAny().isEmpty()) Files.delete(p); else exit = 1; }
                }
                // service, sysrc, pkg unlock, id, pw: answered yes
            } catch (Exception e) {
                exit = 99;
                out = e.toString();
            }
            return new Shell.Result(exit, out, false, List.of(cmd));
        }

        boolean ran(String s) { return commands.stream().anyMatch(x -> x.equals(s)); }
    }

    /** Kafka Connect, MySQL and the kafka user's processes as the uninstall sees them; each call noted in the same list as the commands. */
    static final class FakeLive implements KafkaUninstall.Live {
        final List<String> calls;
        List<String> connectors = List.of("mysql-blog", "mysql-shop");
        int leftovers = 2;

        FakeLive(List<String> calls) { this.calls = calls; }

        @Override public List<String> connectors() { calls.add("live connectors"); return connectors; }
        @Override public boolean deleteWithItsUser(String connector) { calls.add("live delete " + connector); return true; }
        @Override public int dropConnectorUsers() { calls.add("live drop users"); return 1; }
        @Override public int endLeftovers() { calls.add("live end leftovers"); return leftovers; }
    }

    static Path make(Path root, String abs, String content) throws Exception {
        Path p = root.resolve(abs.substring(1));
        Files.createDirectories(p.getParent());
        Files.writeString(p, content);
        return p;
    }

    public static void main(String[] args) throws Exception {
        System.out.println("== 1. Which dependency goes with kafka ==");
        check("bash installed automatically, needed by kafka alone: it goes", KafkaUninstall.onlyKafkaNeedsIt("1", "kafka"));
        check("  installed by hand: it stays", !KafkaUninstall.onlyKafkaNeedsIt("0", "kafka"));
        check("  needed by something else too: it stays", !KafkaUninstall.onlyKafkaNeedsIt("1", "kafka\ngit"));
        check("  needed by nobody, automatic: it goes (kafka was its reason)", KafkaUninstall.onlyKafkaNeedsIt("1", ""));

        System.out.println("\n== 2. /etc/hosts ==");
        String hosts = "::1\t\tlocalhost localhost.my.domain\n127.0.0.1\t\tlocalhost localhost.my.domain\n127.0.0.1 web\n::1 web\n";
        String after = KafkaUninstall.withoutLines(hosts, List.of("127.0.0.1 web", "::1 web"));
        check("the noted lines go, the rest exactly as it was", after.equals("::1\t\tlocalhost localhost.my.domain\n127.0.0.1\t\tlocalhost localhost.my.domain\n"));
        String twice = "127.0.0.1 web\n# mine\n127.0.0.1 web\n";
        check("  a line that was there before stays: once each", KafkaUninstall.withoutLines(twice, List.of("127.0.0.1 web")).equals("# mine\n127.0.0.1 web\n"));
        check("  nothing noted: the same text", KafkaUninstall.withoutLines(hosts, List.of()).equals(hosts));

        System.out.println("\n== 3. The whole uninstall, on a simulated FreeBSD ==");
        Path root = Files.createTempDirectory("kafka-uninstall");
        Path savedRoot = KafkaUninstall.root;
        KafkaUninstall.Runner savedRunner = KafkaUninstall.runner;
        KafkaUninstall.Live savedLive = KafkaUninstall.live;
        try {
            KafkaUninstall.root = root;
            make(root, "/var/db/kafka/meta.properties", "x");
            make(root, "/var/log/kafka/server.log", "x");
            make(root, "/usr/local/etc/kafka/server.properties", "x");
            make(root, "/usr/local/etc/kafka/auth/connect-rest.passwords", "panel: secret");
            make(root, "/usr/local/share/kafka/plugins/debezium/debezium-connector-mysql/a.jar", "x");
            make(root, "/usr/local/etc/cron.d/kafka-logs", "x");
            make(root, "/usr/local/etc/cron.d/someone-elses", "keep me");
            make(root, "/usr/local/kafka/.profile", "x");
            make(root, "/root/kafka-migration-backup/20261101/connector-a.json", "{}");
            make(root, "/etc/hosts", hosts);
            make(root, KafkaUninstall.HOSTS_RECORD, "127.0.0.1 web\n::1 web\nrm -rf /\n");
            FakeBsd bsd = new FakeBsd(root);
            KafkaUninstall.runner = bsd;
            KafkaUninstall.live = new FakeLive(bsd.commands);
            List<String> log = new ArrayList<>();
            boolean ok = KafkaUninstall.run(log::add);
            check("done", ok);
            int stop = bsd.commands.indexOf("service kafka_connect onestop");
            check("each connector deleted with its own MySQL user, then the users left over, before the services stop",
                    bsd.commands.indexOf("live connectors") >= 0 && bsd.commands.indexOf("live connectors") < bsd.commands.indexOf("live delete mysql-blog")
                    && bsd.commands.indexOf("live delete mysql-shop") < bsd.commands.indexOf("live drop users")
                    && bsd.commands.indexOf("live drop users") < stop && stop >= 0);
            check("what is left of the kafka user's processes ended after both services stopped, and said",
                    bsd.commands.indexOf("live end leftovers") > bsd.commands.indexOf("service kafka onestop")
                    && bsd.commands.indexOf("service kafka onestop") > stop && log.contains("   2 processes of the kafka user ended"));
            check("the services stopped, Connect first", bsd.commands.indexOf("service kafka_connect onestop") >= 0
                    && bsd.commands.indexOf("service kafka_connect onestop") < bsd.commands.indexOf("service kafka onestop"));
            check("every rc.conf setting removed", KafkaUninstall.RC_SETTINGS.stream().allMatch(v -> bsd.ran("sysrc -x " + v)));
            check("kafka unlocked, then kafka and bash removed together", bsd.ran("pkg unlock -y kafka") && bsd.ran("pkg delete -y kafka bash")
                    && bsd.commands.indexOf("pkg unlock -y kafka") < bsd.commands.indexOf("pkg delete -y kafka bash"));
            check("the installation's folders gone", !Files.exists(root.resolve("var/db/kafka")) && !Files.exists(root.resolve("var/log/kafka"))
                    && !Files.exists(root.resolve("usr/local/etc/kafka")) && !Files.exists(root.resolve("usr/local/kafka"))
                    && !Files.exists(root.resolve("usr/local/share/kafka")));
            check("  its cron file gone, someone else's cron file and their folder kept",
                    !Files.exists(root.resolve("usr/local/etc/cron.d/kafka-logs")) && Files.exists(root.resolve("usr/local/etc/cron.d/someone-elses")));
            check("  the saved backups of the connectors kept", Files.exists(root.resolve("root/kafka-migration-backup/20261101/connector-a.json")));
            check("/etc/hosts without the two noted lines, the note gone (its other line never read)",
                    Files.readString(root.resolve("etc/hosts")).equals("::1\t\tlocalhost localhost.my.domain\n127.0.0.1\t\tlocalhost localhost.my.domain\n")
                            && !Files.exists(KafkaUninstall.at(KafkaUninstall.HOSTS_RECORD)));
            check("the kafka user and group removed", bsd.ran("pw userdel kafka") && bsd.ran("pw groupdel kafka"));
            check("every step in the log", log.stream().filter(l -> l.matches("[1-8]\\. .*")).count() == 8);

            System.out.println("\n== 4. A package that does not go ==");
            make(root, "/var/db/kafka/meta.properties", "x");
            FakeBsd stuck = new FakeBsd(root);
            stuck.deleteFails = true;
            stuck.bashAutomatic = false;
            KafkaUninstall.runner = stuck;
            FakeLive silent = new FakeLive(stuck.commands);
            silent.connectors = null;
            silent.leftovers = 0;
            KafkaUninstall.live = silent;
            log.clear();
            check("stops, says so", !KafkaUninstall.run(log::add) && log.stream().anyMatch(l -> l.contains("still installed")));
            check("  Kafka Connect that does not answer: said, no connector deleted, the rest goes on",
                    log.contains("1. Kafka Connect does not answer: no connector to delete through it")
                    && stuck.commands.stream().noneMatch(c -> c.startsWith("live delete")) && stuck.ran("service kafka onestop"));
            check("  nothing more removed: the data is still there", Files.exists(root.resolve("var/db/kafka/meta.properties")));
            check("  bash installed by hand was not even asked to go", stuck.ran("pkg delete -y kafka") && !stuck.ran("pkg delete -y kafka bash"));
        } finally {
            KafkaUninstall.root = savedRoot;
            KafkaUninstall.runner = savedRunner;
            KafkaUninstall.live = savedLive;
            try (var w = Files.walk(root)) { w.sorted(java.util.Comparator.reverseOrder()).forEach(x -> x.toFile().delete()); }
        }

        System.out.println("\n== 4b. Nothing real reached by this test ==");
        String source = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/KafkaUninstall.java"), StandardCharsets.UTF_8);
        int from = source.indexOf("public static boolean run(Consumer<String> log)"), to = source.indexOf("private static boolean step(", from);
        String body = from > 0 && to > from ? source.substring(from, to) : "";
        check("the uninstall reaches Kafka Connect, MySQL and the kafka user's processes only through Live, which the test replaces"
                + " (until 29/11/2026 the suite ended the VM's real Kafka)", !body.isEmpty() && !body.contains("KafkaConnect.")
                && !body.contains("DebeziumUser.") && !body.contains("KafkaProcesses.") && !body.contains("Shell.run"));

        System.out.println("\n== 5. The installation and the uninstall agree ==");
        String script = new org.daemoxcp.web.scripts.KafkaScript().getScriptContent();
        check("the installation notes its /etc/hosts lines where the uninstall reads them",
                script.contains("HOSTS_ADDED=\"" + KafkaUninstall.HOSTS_RECORD + "\"") && script.contains(">> \"${HOSTS_ADDED}\""));
        for (String dir : List.of("KAFKA_DATA=\"/var/db/kafka\"", "KAFKA_LOG=\"/var/log/kafka\"", "KAFKA_ETC=\"/usr/local/etc/kafka\"",
                "DEBEZIUM_DIR=\"/usr/local/share/kafka/plugins/debezium\"", "/usr/local/etc/cron.d/kafka-logs", "mkdir -p /usr/local/kafka"))
            check("  " + dir + ": made by the installation, removed by the uninstall",
                    script.contains(dir) && KafkaUninstall.PATHS.stream().anyMatch(p -> dir.contains(p)));

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
