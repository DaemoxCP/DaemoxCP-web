package org.daemoxcp.web;

import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.MenuFiles;
import org.daemoxcp.web.system.SetupState;
import org.daemoxcp.web.system.SetupState.State;
import org.daemoxcp.web.util.LastLine;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The installation started from the terminal menu (ServerSetup, SetupState): its parts one after the other, the first that
 * fails stops it with the reason, tried again it goes on from there; one that was cut is said so; two at once are refused; a
 * script's secret goes in its environment only, never among its arguments nor in the log; a script that fails leaves its
 * last words; the log's last line without the marks of the scripts.
 *
 * Run it from a folder with an empty "database/" in it: java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.ServerSetupTest
 */
public class ServerSetupTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static String states(SetupState.Run r) { return String.join(" ", r.parts().stream().map(p -> p.id() + "=" + p.state()).toList()); }

    /** The copies of a my.cnf of before. */
    static List<String> kept(Path etc) throws Exception {
        try (var all = Files.list(etc)) { return all.map(f -> f.getFileName().toString()).filter(n -> n.contains(".before-install-")).toList(); }
    }

    static void sh(String script) throws Exception {
        Process p = new ProcessBuilder("/bin/sh", "-e", "-c", script).inheritIO().start();
        if (p.waitFor() != 0) check("a part of the script that ends with " + p.exitValue(), false);
    }

    public static void main(String[] args) throws Exception {
        I18n.setCurrent("en");
        Path dir = Path.of("menu-files").toAbsolutePath();
        MenuFiles.in(dir);

        System.out.println("== The parts, one after the other ==");
        check("none yet: nothing to say, nothing at work", SetupState.read() == null && !SetupState.running());
        SetupState.Run r = SetupState.begin(List.of("a", "b", "c"));
        check("begun and not taken up yet", !SetupState.takenUp() && r.left().equals(List.of("a", "b", "c")));
        List<String> done = new ArrayList<>();
        try (AutoCloseable work = MenuFiles.atWork()) {
            check("at work while its lock is held", SetupState.running() && SetupState.takenUp());
            check("  a second one is refused", !SetupState.take());
            boolean ok = SetupState.go(r, id -> { done.add(id); return id.equals("b") ? new String[]{"no network", "look at it"} : null; });
            check("the first that fails stops it: " + states(SetupState.read()), !ok && done.equals(List.of("a", "b")) && states(SetupState.read()).equals("a=DONE b=FAILED c=WAITING"));
        }
        SetupState.Run f = SetupState.read();
        check("over: the reason and what to do kept", !SetupState.running() && f.failed().why().equals("no network") && f.failed().fix().equals("look at it") && f.left().equals(List.of("b", "c")));
        check("its file is root's only", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.resolve("install.json"))).equals("rw-------"));
        r = SetupState.begin(f.left());
        done.clear();
        check("tried again: from there, to the end", SetupState.go(r, id -> { done.add(id); return null; }) && done.equals(List.of("b", "c")) && SetupState.read().done()
                && SetupState.read().failed() == null);
        check("a part that breaks is a part that failed", !SetupState.go(SetupState.begin(List.of("x")), id -> { throw new IllegalStateException("broken"); })
                && SetupState.read().failed().why().contains("broken"));

        System.out.println("\n== An nginx of somebody else's ==");
        ServerSetup.nginxFolder = dir.resolve("nginx");
        Path conf = ServerSetup.nginxFolder.resolve("nginx.conf"), dist = ServerSetup.nginxFolder.resolve("nginx.conf-dist");
        Files.createDirectories(ServerSetup.nginxFolder);
        check("none: no", !ServerSetup.nginxOfOthers());
        Files.writeString(dist, "the package's\n");
        Files.writeString(conf, "the package's\n");
        check("the package's own: no", !ServerSetup.nginxOfOthers());
        Files.writeString(conf, "the package's\nserver { server_name shop.example.net; }\n");
        check("changed by hand: yes", ServerSetup.nginxOfOthers());
        Files.writeString(conf, org.daemoxcp.web.scripts.NginxScript.NGINX_CONF);
        check("the panel's: no", !ServerSetup.nginxOfOthers());

        System.out.println("\n== One that was cut ==");
        r = MenuFiles.now(SetupState.begin(List.of("a", "b")), "a", State.RUNNING, "", "");
        check("its part at work is the one to try again, with the reason", SetupState.read().failed().id().equals("a") && SetupState.read().failed().why().equals(I18n.tr("console.setup.cut")));
        MenuFiles.now(r, "a", State.DONE, "", "");
        check("between two parts: the next one", SetupState.read().failed().id().equals("b"));
        Files.writeString(dir.resolve("install.json"), "{ not json");
        check("a file that cannot be read: as if there were none", SetupState.read() == null);

        System.out.println("\n== What the installation's scripts hold ==");
        // 28/12/2026, on a real server: Kafka's stopped on the refused connection of a curl (set -e) while Kafka Connect was
        // opening its port, and nginx's and MySQL's, run again, on "nginx is locked and may not be modified".
        for (String name : List.of("NginxScript", "MysqlScript", "KafkaScript")) {
            String source = Files.readString(Path.of("src/main/java/org/daemoxcp/web/scripts/" + name + ".java"));
            List<String> stops = new ArrayList<>(), installs = new ArrayList<>();
            for (String line : source.split("\n")) {
                String l = line.strip().replace("\\\"", "'").replaceAll("^\"|(\\\\n)?\" \\+$", "");
                if (l.matches("[A-Z_]+=['\"]?\\$\\(.*(curl|fetch|kafka-[a-z]+\\.sh)\\b.*") && !l.contains("||")
                        // Without the cluster's id there is no Kafka: this one must stop it.
                        && !l.startsWith("CLUSTER_ID=")) stops.add(l);
                if (!l.startsWith("#") && l.contains("pkg install -y ") && !l.matches(".*pkg install -y \\$\\{?MISSING}?")) installs.add(l);
            }
            check(name + ": what a service or the network does not answer does not end it " + stops, stops.isEmpty());
            check("  only what is missing is installed: a protected package that is here is not asked for again " + installs, installs.isEmpty());
        }
        // What a cut attempt had put in is installed again first, and the list goes once everything is on the disk (30/12/2026).
        String setup = Files.readString(Path.of("src/main/java/org/daemoxcp/web/ServerSetup.java"));
        int whole = setup.indexOf("private static String[] whole(");
        String body = setup.substring(whole, setup.indexOf("\n    }\n", whole)), with = setup.substring(setup.indexOf("private static String[] withPackages("));
        check("the parts with packages go between packages_begin and packages_end (WholePackages)", with.substring(0, with.indexOf("\n    }\n")).contains("gone.isEmpty() ? whole(work) :")
                && body.matches("(?s).*SHELL \\+ \"packages_begin 2>&1\".*return work\\.get\\(\\);\\s*} finally \\{[^}]*SHELL \\+ \"packages_end 2>&1\".*"));
        for (String part : List.of("NGINX", "MYSQL", "MYSQL_AGAIN", "KAFKA"))
            check("  " + part, setup.contains("case " + part + " -> onTurn(id, () -> withPackages("));
        check("MySQL's packages: the version that is here", ServerSetup.mysqlPackages(List.of("nginx", "mysql80-client", "mysql80-server")).equals(List.of("mysql80-server", "mysql80-client", "sqlite3", "pv")));
        check("  otherwise 8.4", ServerSetup.mysqlPackages(List.of("nginx")).equals(List.of("mysql84-server", "mysql84-client", "sqlite3", "pv")));

        // What a server gets without having asked: only what the panel uses, and no name, place or account of anybody's.
        String nginxText = new org.daemoxcp.web.scripts.NginxScript().getScriptContent(), kafkaText = new org.daemoxcp.web.scripts.KafkaScript().getScriptContent();
        check("Nginx's: nginx, sqlite3 and zip, nothing else", nginxText.lines().filter(l -> l.startsWith("install_missing ")).toList().equals(List.of("install_missing nginx sqlite3 zip")));
        // Somebody's linked folder is given up before the package puts its files in it, and only once the package is here (30/12/2026).
        for (String s : List.of(nginxText, new org.daemoxcp.web.scripts.MysqlScript().getScriptContent(), kafkaText)) {
            int fetched = s.indexOf("pkg install -F -y $"), unlinked = s.indexOf("was a link:"), installed = s.indexOf("pkg install -y $");
            check("  downloaded, then the link given up, then installed " + fetched + " " + unlinked + " " + installed,
                    0 < fetched && fetched < unlinked && unlinked < installed && s.indexOf("was a link:", unlinked + 1) < 0);
        }
        check("Kafka's: no example that signs in as root", !kafkaText.contains("debezium-mysql-example") && !kafkaText.contains("\"root\""));

        System.out.println("\n== MySQL's my.cnf ==");
        String mysqlText = new org.daemoxcp.web.scripts.MysqlScript().getScriptContent();
        check("the certificates' subjects are only their names", !mysqlText.contains("/C=") && mysqlText.contains("-subj \"/CN=DaemoxCP-Web-CA\"") && mysqlText.contains("-subj \"/CN=DaemoxCP-Web-Server\""));
        Path etc = Files.createDirectories(dir.resolve("mysql")), cnf = etc.resolve("my.cnf"), sample = etc.resolve("my.cnf.sample");
        int from = mysqlText.indexOf("MYCNF=/usr/local/etc/mysql/my.cnf\n"), to = mysqlText.indexOf("echo \"my.cnf written");
        String part = mysqlText.substring(from, to).replace("/usr/local/etc/mysql/my.cnf", cnf.toString());
        Files.writeString(sample, "[mysqld]\nport = 3306\n");
        for (String[] m : new String[][]{{"536870912", "128M"}, {"2147483648", "512M"}, {"4294967296", "1024M"}, {"68719476736", "1024M"}, {"3200000000", "640M"}, {"100000000", "128M"}}) {
            Files.copy(sample, cnf, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            sh("sysctl() { echo " + m[0] + "; }\n" + part);
            String t = Files.readString(cnf);
            check("  a server with " + Long.parseLong(m[0]) / 1048576 + " MB: " + m[1] + " for InnoDB", t.contains("\ninnodb_buffer_pool_size = " + m[1] + "\n") && !t.contains("@"));
        }
        String mine = Files.readString(cnf);
        check("each committed transaction is on the disk", mine.contains("\ninnodb_flush_log_at_trx_commit = 1\n"));
        check("the package's own my.cnf leaves no copy", kept(etc).isEmpty());
        sh("sysctl() { echo 100000000; }\n" + part);
        check("the same written again: no copy", kept(etc).isEmpty() && Files.readString(cnf).equals(mine));
        Files.writeString(cnf, "[mysqld]\nmax_connections = 77 # mine\n");
        sh("sysctl() { echo 100000000; }\n" + part);
        check("one changed by hand: a copy beside the new one " + kept(etc), kept(etc).size() == 1 && Files.readString(etc.resolve(kept(etc).getFirst())).contains("77 # mine")
                && Files.readString(cnf).equals(mine));

        System.out.println("\n== The scripts ==");
        ServerSetup.scripts = Files.createDirectories(dir.resolve("scripts"));
        String secret = "Secret-Not-To-Print-9";
        Path seen = dir.resolve("seen.txt");
        Files.writeString(ServerSetup.scripts.resolve("tell.sh"), "#!/bin/sh\nprintf '%s|%s' \"$#\" \"${DAEMOXCP_TEST_SECRET}\" > '" + seen + "'\necho done\n");
        Files.writeString(ServerSetup.scripts.resolve("bad.sh"), "#!/bin/sh\necho one\necho '[INFO] two'\necho\necho three >&2\necho '=========='\necho '[ERROR] four'\nexit 3\n");
        Files.writeString(ServerSetup.scripts.resolve("ask.sh"), "#!/bin/sh\nif read answer; then echo \"read $answer\"; exit 1; fi\nexit 0\n");
        PrintStream out = System.out;
        ByteArrayOutputStream log = new ByteArrayOutputStream();
        System.setOut(new PrintStream(log, true, StandardCharsets.UTF_8));
        String[] tell, bad, ask;
        try {
            tell = ServerSetup.script("tell.sh", Map.of("DAEMOXCP_TEST_SECRET", secret));
            bad = ServerSetup.script("bad.sh", Map.of());
            ask = ServerSetup.script("ask.sh", Map.of());
        } finally {
            System.setOut(out);
        }
        String text = log.toString(StandardCharsets.UTF_8);
        check("the secret in its environment, no argument at all, never in the log", tell == null && Files.readString(seen).equals("0|" + secret) && !text.contains(secret));
        check("its lines in the log, errors too", text.contains("one\n") && text.contains("three\n") && text.contains("[ERROR] four"));
        check("one that fails: its code and its last words" + (bad == null ? "" : " (" + bad[0].replace("\n", " / ") + ")"), bad != null && bad[0].contains("bad.sh") && bad[0].contains("3") && bad[0].endsWith("two\nthree\nfour")
                || bad != null && !bad[1].isBlank());
        check("one that asks a question gets the end of the file, and is not waited for ever", ask == null);

        System.out.println("\n== The last line of the log ==");
        check("the last one that says something", LastLine.in("one\n[INFO] Installing nginx\n=====\n\n", 70).equals("Installing nginx"));
        check("a progress line that writes over itself: its last state", LastLine.in("Fetching a.pkg:  10%\rFetching a.pkg: 100%\n", 70).equals("Fetching a.pkg: 100%"));
        check("without colours", LastLine.in("\u001B[32m[DONE] PHP ready\u001B[0m", 70).equals("PHP ready"));
        check("cut to the width, and that it is", LastLine.in("word ".repeat(40), 20).length() == 20 && LastLine.in("word ".repeat(40), 20).endsWith(" ..."));
        check("a new part has said nothing yet: not what the one before did", LastLine.in("Installing nginx\n\n--- php ---\n=== DONE 2026-12-28T13:00:00Z ===\n", 70).isEmpty());
        check("  its first words", LastLine.in("Installing nginx\n\n--- php ---\n  | the base\n", 70).equals("the base"));
        check("a list of files is not what it is doing", LastLine.in("$ freebsd-update install\n/usr/share/zoneinfo/zone.tab\n/etc/ssl/openssl.cnf\n", 70).equals("$ freebsd-update install"));
        check("nothing yet: nothing", LastLine.in("", 20).isEmpty());

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
