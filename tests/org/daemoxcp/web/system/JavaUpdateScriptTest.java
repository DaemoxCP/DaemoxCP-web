package org.daemoxcp.web.system;

import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The program that updates the Java the panel runs on (daemoxcp-web-java, carried by the jar), one defect at a time.
 *
 * <p>The program is the real one; round it, in a folder of its own for each case (DAEMOXCP_WEB_JAVA_TEST), a small
 * server made of scripts: pkg with its version, its locks and its database, the four services with their processes and
 * ports, Java itself. Nothing of the machine is touched, so it runs beside a working panel. What only a real server can
 * tell (Kafka really stopped, the sites served meanwhile, a power cut) is tried on the VM with the same cases.
 *
 * <ol>
 *   <li>Its text: no network, no signal to a pattern, no fixed name in the temporary folders, no signal ignored for
 *   those it starts; every state, step and reason it writes is known to the panel and has its words in both languages.</li>
 *   <li>The round that goes well, with everything and with the panel alone.</li>
 *   <li>Stopped before Java is touched: another plan, another job, no space, another program, no copy, no port, a
 *   service that does not stop. What had been stopped runs again.</li>
 *   <li>The Java from before by itself: pkg that fails, a new Java that does not run, a service that does not answer.</li>
 *   <li>Cut in the middle at every step, by force and by a signal, and at the server's start after a power cut.</li>
 *   <li>What it refuses: a plan that is not one, a folder of others, wrong words.</li>
 * </ol>
 *
 * As root on FreeBSD: java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.JavaUpdateScriptTest
 */
public class JavaUpdateScriptTest {

    static int failed = 0;
    static Path script;
    static final String OLD = "25.0.4+7.f.1_1", NEW = "25.0.5.1+2.f.1_1", ALL = "daemoxcp_ftp daemoxcp_web kafka kafka_connect";

    static synchronized void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    // ===================== the small server =====================

    static final String PKG = """
            #!/bin/sh
            # pkg, as far as the program asks it. The state is in $F: version, lock, database copies.
            F=@T@/fake; echo "pkg $*" >> $F/calls
            db=$F/db; case ${1:-} in -o) db=${2#PKG_DBDIR=}; shift 2 ;; esac
            java_of() { if [ -e $F/broken ] && [ "$1" = @NEW@ ]; then printf '#!/bin/sh\\nexit 1\\n'; else printf '#!/bin/sh\\necho "openjdk version %s" >&2\\n' "$1"; fi > @T@/jdk/bin/java; chmod 755 @T@/jdk/bin/java; }
            slow() { [ ! -e $F/hold-$1 ] || { touch $F/at-$1; while [ -e $F/hold-$1 ]; do sleep 0.05; done; }; }
            case "$1 ${2:-}" in
                "config PKG_DBDIR") echo $F/db ;;
                "config PKG_CACHEDIR") echo $F/cache ;;
                "query %v") cat $F/version ;;
                "query %k") cat $F/db/locked ;;
                "lock -qy") [ -e $F/nolock ] || echo 1 > $db/locked ;;
                "unlock -qy") echo 0 > $db/locked ;;
                "check -sq") [ ! -e @T@/jdk/half ] ;;
                "create -l") slow keep; [ ! -e $F/nocopy ] || exit 1; echo kept > "$5/$6-$(cat $F/version).pkg" ;;
                "upgrade -n") [ "$(cat $db/locked)" = 0 ] && cat $F/plan-now ;;
                "upgrade -y") touch $F/pkg-runs; : > @T@/jdk/half; : > @T@/jdk/.pkgtemp.x; slow install
                    if [ -e $F/fails ]; then rm -f @T@/jdk/half $F/pkg-runs; echo "planted: no"; exit 70; fi
                    java_of @NEW@; echo @NEW@ > $F/version; rm -f @T@/jdk/half @T@/jdk/.pkgtemp.x; echo another >> @T@/usr/local/etc/javavms; rm -f $F/pkg-runs ;;
                "add -f") slow back; [ ! -e $F/noway ] || exit 1; v=${3##*/openjdk25-}; v=${v%.pkg}; java_of "$v"; echo "$v" > $F/version; rm -f @T@/jdk/half; echo another >> @T@/usr/local/etc/javavms ;;
                *) echo "pkg: not foreseen: $*" >> $F/unforeseen; exit 1 ;;
            esac
            """;

    /** A process is a file of $F/procs named after its pid: its user, its port (or -), its command. */
    static final String SERVICE = """
            #!/bin/sh
            F=@T@/fake; echo "service $*" >> $F/calls
            # What is started must not keep the update's locks open, and the panel finds the turn of the packages free.
            [ $2 = onestatus ] || for d in 8 9; do if ( eval ": >&$d" ) 2>/dev/null; then echo "$* has descriptor $d" >> $F/unforeseen; fi; done
            [ "$*" != "daemoxcp_web onestart" ] || lockf -s -t 0 @T@/var/db/daemoxcp-web/package-turn.lock true || echo "the turn is not free for the panel" >> $F/unforeseen
            case $1 in kafka) u=kafka; p=9092; c="java kafka.Kafka" ;; kafka_connect) u=kafka; p=8083; c="java org.apache.kafka.connect.cli.ConnectDistributed x" ;;
                daemoxcp_ftp) u=daemoxcp_ftp; p=-; c="java ftp" ;; daemoxcp_web) u=daemoxcp_web; p=2096; c="java -jar @T@/panel.jar --web-part" ;; esac
            case $2 in
                onestatus) [ -e $F/up-$1 ] ;;
                onestop) touch $F/at-stop; while [ -e $F/hold-stop ]; do sleep 0.05; done
                    [ ! -e $F/stays-$1 ] || exit 1
                    rm -f $F/up-$1; for f in $F/procs/*; do [ -e $f ] || continue; read -r s rest < $f; [ "$s" != "$1" ] || [ -e $F/hangs-$1 ] || rm -f $f; done ;;
                onestart) touch $F/at-start; while [ -e $F/hold-start ]; do sleep 0.05; done
                    if [ -e $F/no-$1 ] && [ "$(cat $F/version)" = @NEW@ ]; then exit 1; fi
                    [ ! -e $F/never-$1 ] || exit 1
                    n=$(cat $F/next); echo $((n + 1)) > $F/next; echo "$1 $u $p $c" > $F/procs/$n; touch $F/up-$1; echo $1 >> $F/started
                    # The page answers at once, the whole panel is there a little later; on a Java that breaks only the root part, never.
                    if [ $1 = daemoxcp_web ]; then rm -f @T@/var/run/daemoxcp-web/started
                        [ -e $F/unmarked ] || { [ -e $F/half-daemoxcp_web ] && [ "$(cat $F/version)" = @NEW@ ]; } || echo $n > @T@/var/run/daemoxcp-web/started; fi ;;
            esac
            """;

    static final String PGREP = """
            #!/bin/sh
            F=@T@/fake
            case "$*" in "-x java") cd $F/procs && ls ;; "-U 0 -x pkg|pkg-static") [ -e $F/pkg-runs ] ;; *) echo "pgrep: $*" >> $F/unforeseen; exit 1 ;; esac
            """;

    static final String PS = """
            #!/bin/sh
            F=@T@/fake; for p; do :; done; f=$F/procs/$p
            case "$*" in
                "-o user= -p "*) [ -e $f ] && { read -r s u rest < $f; echo $u; } ;;
                "-ww -o command= -p "*) if [ -e $f ]; then read -r s u q c < $f; echo "$c"; else exec /bin/ps "$@"; fi ;;
                "-ww -o user= -o command= -p "*) [ -e $f ] && { read -r s u q c < $f; echo "$u $c"; } ;;
                "-ww -x -U kafka -o pid= -o command=") for f in $F/procs/*; do [ -e $f ] || continue; read -r s u q c < $f; [ $u != kafka ] || echo "${f##*/} $c"; done ;;
                *) echo "ps: $*" >> $F/unforeseen; exit 1 ;;
            esac
            """;

    static final String PROCSTAT = """
            #!/bin/sh
            f=@T@/fake/procs/$3; [ -e $f ] || exit 1; read -r s rest < $f
            case $s in elsewhere) echo "$3 java /usr/local/openjdk21/bin/java" ;; *) echo "$3 java @T@/jdk/bin/java" ;; esac
            """;

    static final String SOCKSTAT = """
            #!/bin/sh
            for f in @T@/fake/procs/*; do [ -e $f ] || continue; read -r s u q c < $f; [ $q != - ] || continue
                case "$*" in *"-p "*) [ "${5:-}" = $q ] || continue ;; esac; echo "$u java ${f##*/} 9 tcp4 *:$q *:*"; done
            """;

    /** One small server with everything on. */
    static final class Server {
        final Path t, f, dir;
        String wait = "3", start = "2";

        Server() throws Exception {
            t = Files.createTempDirectory(Path.of("/var/tmp"), "java-script-test");
            Files.setPosixFilePermissions(t, PosixFilePermissions.fromString("rwx------"));
            f = t.resolve("fake");
            dir = t.resolve("var/db/daemoxcp-web/java-update");
            for (String s : List.of("fake/procs", "fake/db", "fake/cache", "bin", "jdk/bin", "var/db/daemoxcp-web/java-update", "var/run/daemoxcp-web",
                    "var/tmp", "usr/local/etc/rc.d")) Files.createDirectories(t.resolve(s));
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
            for (Map.Entry<String, String> e : Map.of("pkg", PKG, "service", SERVICE, "pgrep", PGREP, "ps", PS, "procstat", PROCSTAT, "sockstat", SOCKSTAT,
                    "openssl", "#!/bin/sh\nls @T@/fake/up-daemoxcp_web >/dev/null 2>&1 && echo 'HTTP/1.1 200 OK'\n",
                    "df", "#!/bin/sh\necho x; echo \"x 1 1 $(cat @T@/fake/free) 1% /\"\n", "du", "#!/bin/sh\necho \"400000 $2\"\n").entrySet()) tool(e.getKey(), e.getValue());
            put("version", OLD); put("free", "9000000"); put("next", "100"); put("db/locked", "1");
            put("plan-now", "Installed packages to be UPGRADED:\n\topenjdk25: " + OLD + " -> " + NEW + " [FreeBSD-ports]\n\nNumber of packages to be upgraded: 1");
            Files.writeString(t.resolve("usr/local/etc/javavms"), "/usr/local/openjdk25/bin/java\n");
            sh("cd " + t + " && fake=1; printf '#!/bin/sh\\necho \"openjdk version " + OLD + "\" >&2\\n' > jdk/bin/java; chmod 755 jdk/bin/java");
            plan("");
            for (String s : List.of("kafka", "kafka_connect", "daemoxcp_ftp", "daemoxcp_web")) sh(t + "/bin/service " + s + " onestart");
            for (String s : List.of("started", "calls", "at-start")) Files.deleteIfExists(f.resolve(s));
        }

        void tool(String name, String text) throws IOException {
            Path p = t.resolve("bin/" + name);
            Files.writeString(p, text.replace("@T@", t.toString()).replace("@NEW@", NEW).replace("@OLD@", OLD));
            Files.setPosixFilePermissions(p, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
        void put(String name, String text) throws IOException { Files.writeString(f.resolve(name), text + "\n"); }
        Server plant(String... names) throws IOException { for (String n : names) put(n, ""); return this; }
        void free(String name) throws IOException { Files.deleteIfExists(f.resolve(name)); }
        void plan(String more) throws IOException {
            Files.writeString(dir.resolve("plan"), "package=openjdk25\nhome=" + t + "/jdk\nfrom=" + OLD + "\nto=" + NEW + "\njar=" + t + "/panel.jar\nlog=\n"
                    + "unlock=openjdk25\nchange=upgrade openjdk25 " + OLD + " " + NEW + "\n" + more);
        }
        String read(String name) throws IOException { Path p = f.resolve(name); return Files.exists(p) ? Files.readString(p).trim() : ""; }
        String value(String key) throws IOException {
            Path p = dir.resolve("status");
            if (!Files.exists(p)) return "";
            for (String l : Files.readAllLines(p)) if (l.startsWith(key + "=")) return l.substring(key.length() + 1).trim();
            return "";
        }
        String ups() throws IOException {
            TreeSet<String> s = new TreeSet<>();
            try (var l = Files.list(f)) { l.map(p -> p.getFileName().toString()).filter(n -> n.startsWith("up-")).forEach(n -> s.add(n.substring(3))); }
            return String.join(" ", s);
        }

        Process begin(String... words) throws IOException {
            List<String> cmd = new ArrayList<>(List.of("/bin/sh", script.toString()));
            cmd.addAll(List.of(words));
            ProcessBuilder b = new ProcessBuilder(cmd).redirectErrorStream(true).redirectInput(new java.io.File("/dev/null"))
                    .redirectOutput(ProcessBuilder.Redirect.appendTo(t.resolve("log").toFile()));
            b.environment().putAll(Map.of("DAEMOXCP_WEB_JAVA_TEST", t.toString(), "DAEMOXCP_WEB_JAVA_WAIT", wait, "DAEMOXCP_WEB_JAVA_START", start,
                    "DAEMOXCP_WEB_JAVA_STOP", "2"));
            return b.start();
        }
        int run(String... words) throws Exception { return end(begin(words)); }
        int end(Process p) throws Exception { return p.waitFor(90, TimeUnit.SECONDS) ? p.exitValue() : -1; }
        String log() throws IOException { return Files.readString(t.resolve("log")); }

        /** Waits for the program to be where a script holds it. */
        void until(String name) throws Exception {
            for (int i = 0; i < 600 && !Files.exists(f.resolve(name)); i++) Thread.sleep(50);
            if (!Files.exists(f.resolve(name))) throw new IllegalStateException(name + " never came");
        }

        /** How it ended, and all that must be true whatever happened. */
        void ends(String what, int code, int wantCode, String state, String reason, String detail, String version, String up) throws Exception {
            String now = code + " " + value("state") + " " + value("reason") + " " + value("detail") + " " + read("version");
            String want = wantCode + " " + state + " " + reason + " " + detail + " " + version;
            check(what + ": " + state + (reason.isEmpty() ? "" : ", " + reason) + (now.equals(want) ? "" : "  -> " + now + "\n" + log()), now.equals(want));
            List<String> wrong = new ArrayList<>();
            if (!read("db/locked").equals("1") && !"unprotected".equals(reason)) wrong.add("not protected");
            if (!ups().equals(up)) wrong.add("running: " + ups());
            if (!Files.readString(t.resolve("usr/local/etc/javavms")).equals("/usr/local/openjdk25/bin/java\n")) wrong.add("the list of Javas changed");
            if (Files.exists(t.resolve("usr/local/etc/rc.d/daemoxcp_web_java"))) wrong.add("the step of the next start still there");
            try (var l = Files.list(t.resolve("var/tmp"))) { if (l.findAny().isPresent()) wrong.add("a temporary folder left"); }
            try (var l = Files.list(dir)) { l.map(p -> p.getFileName().toString()).filter(n -> n.startsWith(".")).forEach(n -> wrong.add(n + " left")); }
            if (Files.exists(t.resolve("jdk/.pkgtemp.x"))) wrong.add("a file pkg had unpacked left");
            if (Files.exists(dir.resolve("stopping.lock"))) wrong.add("the stop's lock left");
            if (!"no_java".equals(reason) && Files.exists(t.resolve("jdk/half"))) wrong.add("Java is not whole");
            if (!read("unforeseen").isEmpty()) wrong.add(read("unforeseen"));
            check("  protected, " + (up.isEmpty() ? "nothing" : up) + " running, nothing left behind" + (wrong.isEmpty() ? "" : "  -> " + wrong + "\n" + log()), wrong.isEmpty());
        }
        void away() throws Exception { sh("rm -rf '" + t + "'"); }
    }

    static String sh(String text) throws Exception {
        Process p = new ProcessBuilder("/bin/sh", "-c", text).redirectErrorStream(true).start();
        p.getOutputStream().close();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        p.waitFor();
        return out.trim();
    }

    /** The process that does the steps, child of the one the panel started. */
    static String stepsOf(Process update) throws Exception { return sh("/bin/pgrep -P " + update.pid()); }

    // ===================== the cases =====================

    interface Case { void run(Server s) throws Exception; }
    static final Map<String, Case> CASES = new TreeMap<>();

    static void cases() {
        CASES.put("20 goes well", s -> {
            Process p = s.plant("hold-keep").begin("update");
            s.until("at-keep");
            check("while it works: running, its step, its own pid", s.value("state").equals("running") && s.value("step").equals("keep") && s.value("pid").equals("" + p.pid()));
            s.free("hold-keep");
            s.ends("the round that goes well", s.end(p), 0, "done", "", "", NEW, ALL);
            check("  stopped the panel first, started it last", s.read("started").replace('\n', ' ').equals("kafka kafka_connect daemoxcp_ftp daemoxcp_web")
                    && s.read("calls").indexOf("service daemoxcp_web onestop") < s.read("calls").indexOf("service kafka onestop"));
            check("  the Java from before kept in its folder", Files.exists(s.dir.resolve("old/openjdk25-" + OLD + ".pkg")));
            check("  its database never unlocked before the services were stopped", s.read("calls").indexOf("\npkg unlock -qy openjdk25") > s.read("calls").indexOf("service kafka onestop"));
            check("  the end as the panel's list of jobs reads it", s.log().contains("=== end: completed after "));
            check("  finish after it: nothing to do", s.run("finish") == 0 && s.log().contains("No update of Java to finish.") && s.value("state").equals("done"));
        });
        CASES.put("21 the panel alone", s -> {
            for (String n : List.of("kafka", "kafka_connect", "daemoxcp_ftp")) sh(s.t + "/bin/service " + n + " onestop");
            s.free("calls"); s.free("at-stop");
            s.ends("without Kafka and without FTP", s.run("update"), 0, "done", "", "", NEW, "daemoxcp_web");
            check("  neither started", s.read("started").equals("daemoxcp_web"));
        });
        CASES.put("22 not protected again", s -> s.plant("nolock").ends("pkg does not protect it again", s.run("update"), 0, "done", "unprotected", "openjdk25", NEW, ALL));

        CASES.put("30 another plan", s -> {
            s.plan("change=install surprise 1.0\n");
            s.ends("pkg would do something else", s.run("update"), 3, "unchanged", "plan", "", OLD, ALL);
            check("  nothing stopped", !s.read("calls").contains("onestop"));
        });
        CASES.put("31 another version", s -> {
            s.put("version", "25.0.9");
            s.ends("another version installed meanwhile", s.run("update"), 3, "unchanged", "plan", "", "25.0.9", ALL);
        });
        CASES.put("32 another job", s -> {
            s.wait = "1";
            Process hold = new ProcessBuilder("/usr/bin/lockf", s.t + "/var/db/daemoxcp-web/package-turn.lock", "/bin/sleep", "20").start();
            Thread.sleep(300);
            s.ends("another job on the packages", s.run("update"), 3, "unchanged", "busy", "", OLD, ALL);
            hold.descendants().forEach(ProcessHandle::destroy);
            hold.destroy();
        });
        CASES.put("33 the panel's update", s -> {
            Process hold = new ProcessBuilder("/usr/bin/lockf", s.t + "/var/run/daemoxcp-web-update.lock", "/bin/sleep", "20").start();
            Thread.sleep(300);
            s.ends("an update of the panel at work", s.run("update"), 3, "unchanged", "busy", "", OLD, ALL);
            hold.descendants().forEach(ProcessHandle::destroy);
            hold.destroy();
        });
        CASES.put("34 no space", s -> { s.put("free", "1000000"); s.ends("little space", s.run("update"), 3, "unchanged", "space", "1293 MB", OLD, ALL); });
        CASES.put("35 another program", s -> {
            s.put("procs/50", "other alice - java -jar /home/alice/app.jar");
            check("the users of other programs, for the panel's check", s.run("others", s.t + "/jdk", s.t + "/panel.jar") == 0 && s.log().equals("alice\n"));
            s.ends("a program of others on this Java", s.run("update"), 3, "unchanged", "other_java", "alice", OLD, ALL);
            check("  nothing stopped", !s.read("calls").contains("onestop"));
        });
        CASES.put("36 on another Java", s -> {
            s.put("procs/50", "elsewhere alice - java -jar /home/alice/app.jar");
            s.put("procs/51", "helper bob - java -cp " + s.t + "/panel.jar SiteFilesWorker");
            check("a program on another Java, and the panel's helper on a site's files: nobody to name", s.run("others", s.t + "/jdk", s.t + "/panel.jar") == 0 && s.log().isEmpty());
            s.free("procs/51");
            s.ends("a program on another Java does not stop it", s.run("update"), 0, "done", "", "", NEW, ALL);
        });
        CASES.put("37 no copy", s -> s.plant("nocopy").ends("the package of now cannot be kept", s.run("update"), 3, "unchanged", "copy", "", OLD, ALL));
        CASES.put("38 no port", s -> {
            sh("sed -i '' 's/ 2096 / - /' " + s.f + "/procs/*");
            s.ends("the panel answers nowhere", s.run("update"), 3, "unchanged", "port", "", OLD, ALL);
        });
        CASES.put("39 does not stop", s -> {
            s.ends("Kafka does not stop", s.plant("stays-kafka").run("update"), 3, "unchanged", "not_stopped", "kafka", OLD, ALL);
            check("  what had been stopped runs again", s.read("started").replace('\n', ' ').equals("kafka_connect daemoxcp_ftp daemoxcp_web"));
        });

        CASES.put("40 pkg fails", s -> s.plant("fails").ends("pkg does not install it", s.run("update"), 3, "back", "install", "", OLD, ALL));
        CASES.put("41 does not run", s -> s.plant("broken").ends("the new Java does not run", s.run("update"), 3, "back", "broken", "", OLD, ALL));
        CASES.put("42 Kafka on the new", s -> s.plant("no-kafka").ends("Kafka does not answer on the new one", s.run("update"), 3, "back", "services", "kafka", OLD, ALL));
        CASES.put("43 the panel on the new", s -> s.plant("no-daemoxcp_web").ends("the panel does not answer on the new one", s.run("update"), 3, "back", "services", "daemoxcp_web", OLD, ALL));
        CASES.put("43 half a panel on the new", s -> {
            s.plant("half-daemoxcp_web").ends("on the new one the page answers, and the rest of the panel never starts", s.run("update"), 3, "back", "services", "daemoxcp_web", OLD, ALL);
            check("  tried on the new one, then started on the one from before", s.read("started").lines().filter("daemoxcp_web"::equals).count() == 2);
        });
        CASES.put("43 no mark before", s -> {
            Files.delete(s.t.resolve("var/run/daemoxcp-web/started"));
            s.plant("unmarked").ends("a panel that cannot say it has started is not asked for it", s.run("update"), 0, "done", "", "", NEW, ALL);
        });
        CASES.put("44 no way back", s -> s.plant("broken", "noway").ends("neither the new one nor the way back", s.run("update"), 1, "failed", "no_java", "broken", NEW, ALL));
        CASES.put("45 not started again", s -> s.plant("fails", "never-kafka").ends("back, and Kafka does not start", s.run("update"), 1, "failed", "not_started", "kafka", OLD,
                "daemoxcp_ftp daemoxcp_web kafka_connect"));

        for (String step : List.of("keep", "stop", "install", "start")) {
            boolean installed = step.equals("install") || step.equals("start");
            for (String how : List.of("KILL", "TERM")) CASES.put("50 " + how + " at " + step, s -> {
                Process p = s.plant("hold-" + step).begin("update");
                s.until("at-" + step);
                sh("kill -" + how + " " + stepsOf(p));
                s.free("hold-" + step);
                s.ends("its steps ended with " + how + " at: " + step, s.end(p), installed ? 0 : 3, installed ? "done" : "back", how.equals("KILL") ? "interrupted" : "signal", "",
                        installed ? NEW : OLD, ALL);
            });
            CASES.put("51 both at " + step, s -> {
                Process p = s.plant("hold-" + step).begin("update");
                s.until("at-" + step);
                String steps = stepsOf(p);
                sh("kill -KILL " + p.pid() + " " + steps);
                s.end(p);
                check("the whole program killed at: " + step + "; the state still says running", s.value("state").equals("running"));
                if (!step.equals("keep")) check("  the step of the server's next start is there, before Kafka and the panel",
                        Files.readString(s.t.resolve("usr/local/etc/rc.d/daemoxcp_web_java")).contains("# BEFORE: kafka kafka_connect daemoxcp_ftp daemoxcp_web"));
                s.free("hold-" + step);
                s.ends("  and finish puts it in order", s.run("finish"), installed ? 0 : 3, installed ? "done" : "back", "interrupted", "", installed ? NEW : OLD, ALL);
            });
            CASES.put("52 power at " + step, s -> {
                Process p = s.plant("hold-" + step).begin("update");
                s.until("at-" + step);
                sh("kill -KILL " + p.pid() + " " + stepsOf(p));
                s.end(p);
                // The power goes: no process is left, no service runs, what pkg was writing stays as it is.
                sh("for q in $(/bin/pgrep -f '^/bin/sh " + s.t + "/bin/'); do kill -KILL $q; done; cd " + s.f + " && rm -f procs/* up-* pkg-runs hold-* started calls; true");
                s.ends("the power gone at: " + step + ", at the next start the Java from before", s.run("finish", "--boot"), 3, "back", "interrupted", "", OLD, "");
                check("  and it starts nothing: the server's start does", !s.read("calls").contains("onestart"));
            });
        }
        // The stop goes on after who asked for it was killed: a panel started before it ends would be stopped by it.
        CASES.put("52 a stop that lasts", s -> {
            Process p = s.plant("hold-stop").begin("update");
            s.until("at-stop");
            sh("kill -KILL " + stepsOf(p));
            Thread.sleep(1500);
            boolean waited = p.isAlive() && s.read("started").isEmpty();
            s.free("hold-stop");
            s.ends("its steps killed while the panel stops, and the stop goes on", s.end(p), 3, "back", "interrupted", "", OLD, ALL);
            check("  nothing is started before that stop has ended", waited);
        });
        CASES.put("53 pkg killed", s -> {
            Process p = s.plant("hold-install").begin("update");
            s.until("at-install");
            sh("for q in $(/bin/pgrep -f '^/bin/sh " + s.t + "/bin/pkg upgrade -y'); do kill -KILL $q; done; rm -f " + s.f + "/pkg-runs");
            s.ends("pkg killed while it installs", s.end(p), 3, "back", "install", "", OLD, ALL);
        });
        CASES.put("54 cut on the way back", s -> {
            Process p = s.plant("no-kafka", "hold-back").begin("update");
            s.until("at-back");
            sh("kill -KILL " + p.pid() + " " + stepsOf(p) + "; for q in $(/bin/pgrep -f '^/bin/sh " + s.t + "/bin/pkg add'); do kill -KILL $q; done");
            s.end(p);
            check("cut on the way back: the state says so", s.value("step").equals("back"));
            s.free("hold-back");
            s.ends("  and finish does not keep the new one, which had failed", s.run("finish"), 3, "back", "interrupted", "", OLD, ALL);
        });
        CASES.put("55 cut, then not answering", s -> {
            Process p = s.plant("no-kafka", "hold-start").begin("update");
            s.until("at-start");
            sh("kill -KILL " + stepsOf(p));
            s.free("hold-start");
            s.ends("cut while starting, and Kafka does not answer on the new one", s.end(p), 3, "back", "services", "kafka", OLD, ALL);
        });
        CASES.put("56 power, no copy", s -> {
            Process p = s.plant("hold-start").begin("update");
            s.until("at-start");
            sh("kill -KILL " + p.pid() + " " + stepsOf(p));
            s.end(p);
            sh("for q in $(/bin/pgrep -f '^/bin/sh " + s.t + "/bin/'); do kill -KILL $q; done; cd " + s.f + " && rm -f procs/* up-* hold-*; rm -rf " + s.dir + "/old");
            s.ends("the power gone and the copy lost: the new one, which is whole", s.run("finish", "--boot"), 0, "done", "interrupted", "", NEW, "");
        });
        CASES.put("57 two at once", s -> {
            Process p = s.plant("hold-keep").begin("update");
            s.until("at-keep");
            check("finish while the update works: left to it", s.run("finish") == 1 && s.log().contains("The update is still at work (pid " + p.pid() + ")."));
            s.free("hold-keep");
            s.ends("  which ends well", s.end(p), 0, "done", "", "", NEW, ALL);
        });

        CASES.put("60 what it refuses", s -> {
            for (String bad : List.of("home=/usr/local/../etc", "from=" + NEW, "package=-x", "package=a b", "to=1;id", "jar=relative", "log=x")) {
                s.plan("");
                String key = bad.substring(0, bad.indexOf('='));
                Files.writeString(s.dir.resolve("plan"), Files.readString(s.dir.resolve("plan")).replaceFirst("(?m)^" + key + "=.*$", Matcher.quoteReplacement(bad)));
                check("a plan with " + bad + ": refused", s.run("update") == 1 && s.value("state").isEmpty());
            }
            s.plan("unlock=../x\n");
            check("a plan that unlocks ../x: refused", s.run("update") == 1);
            Files.delete(s.dir.resolve("plan"));
            check("no plan: refused", s.run("update") == 1 && s.run("finish") == 1 && s.value("state").isEmpty());
            s.plan("");
            Files.setPosixFilePermissions(s.dir, PosixFilePermissions.fromString("rwxr-xr-x"));
            check("a folder others can read: refused", s.run("update") == 1 && s.log().contains("is not a folder of root's alone"));
            Files.setPosixFilePermissions(s.dir, PosixFilePermissions.fromString("rwx------"));
            check("wrong words: the usage, exit 2", s.run() == 2 && s.run("update", "now") == 2 && s.run("finish", "x") == 2 && s.run("others", "/x") == 2
                    && s.run("others", "x", "/y") == 2 && s.log().contains("daemoxcp-web-java finish --boot"));
            check("nothing of it touched the server", s.ups().equals(ALL) && s.read("calls").isEmpty());
            check("status before any update", s.run("status") == 0 && s.log().contains("No update of the panel's Java yet."));
        });
    }

    // ===================== its text =====================

    static List<String> found(String text, String regex) {
        List<String> l = new ArrayList<>();
        Matcher m = Pattern.compile(regex, Pattern.MULTILINE).matcher(text);
        while (m.find()) l.add(m.group(1));
        return l;
    }

    static String key(String reason) {
        Matcher m = Pattern.compile("_([a-z])").matcher(reason);
        return m.replaceAll(r -> r.group(1).toUpperCase());
    }

    static void text(String text) throws Exception {
        String code = text.replaceAll("(?m)^\\s*#.*$", "");
        check("only plain characters", text.chars().allMatch(c -> c == '\n' || c == '\t' || c >= 32 && c < 127));
        List<String> bad = List.of("\\b(fetch|wget)\\b", "\\b(pkill|killall)\\b", "trap ''", "(?<![$\\w}])/tmp/", "https?://(?!127\\.0\\.0\\.1)", "pkg update");
        for (String b : bad) check("never " + b, !Pattern.compile(b).matcher(code).find());
        check("  the same look sees each of them", Pattern.compile(bad.get(0)).matcher("fetch x").find() && Pattern.compile(bad.get(1)).matcher("pkill java").find()
                && Pattern.compile(bad.get(3)).matcher("> /tmp/x").find() && Pattern.compile(bad.get(4)).matcher("https://example.net").find());
        TreeSet<String> steps = new TreeSet<>(found(code, "status (?:running|\"\\$1\") ([a-z_]+)"));
        TreeSet<String> reasons = new TreeSet<>(found(code, "nothing_done ([a-z_]+) "));
        reasons.addAll(found(code, "finished (?:done|failed|back|unchanged) ([a-z_]+) "));
        reasons.addAll(found(code, "go_back ([a-z_]+) "));
        reasons.addAll(found(code, "repair ([a-z_]+)"));
        check("its steps are the ones the panel knows: " + steps, steps.equals(new TreeSet<>(JavaUpdate.STEPS)));
        check("its reasons too: " + reasons, reasons.equals(new TreeSet<>(JavaUpdate.REASONS)));
        for (String lang : List.of("en", "it")) {
            JSONObject w = new JSONObject(new String(JavaUpdateScriptTest.class.getResourceAsStream("/lang/" + lang + ".json").readAllBytes(), StandardCharsets.UTF_8));
            List<String> missing = new ArrayList<>();
            for (String s : steps) if (!s.equals("end") && w.optString("uc.javaStep." + s).isEmpty()) missing.add(s);
            for (String r : reasons) if (w.optString("uc.javaWhy." + key(r)).isEmpty() && !r.equals("signal")) missing.add(r);
            check("the page has the words of each, " + lang + (missing.isEmpty() ? "" : ": missing " + missing), missing.isEmpty());
        }
        check("it is the shell's: sh -n", sh("sh -n '" + script + "'; echo $?").equals("0"));
    }

    public static void main(String[] args) throws Exception {
        if (!"root".equals(System.getProperty("user.name")) || !"FreeBSD".equals(System.getProperty("os.name"))) {
            System.out.println("As root on FreeBSD.");
            System.exit(2);
        }
        script = Files.createTempDirectory(Path.of("/var/tmp"), "java-script").resolve("daemoxcp-web-java");
        Files.write(script, JavaUpdate.carried());
        try {
            System.out.println("== 1. Its text ==");
            text(Files.readString(script));
            System.out.println("\n== 2-6. One case at a time, each on a server of its own ==");
            cases();
            // Each case has its own folder and mostly waits: a few together.
            ExecutorService some = Executors.newFixedThreadPool(6);
            Map<String, Future<?>> all = new TreeMap<>();
            for (Map.Entry<String, Case> c : CASES.entrySet()) {
                if (args.length > 0 && !c.getKey().contains(args[0])) continue;
                all.put(c.getKey(), some.submit(() -> {
                    Server s = new Server();
                    try { c.getValue().run(s); } finally { s.away(); }
                    return null;
                }));
            }
            for (Map.Entry<String, Future<?>> f : all.entrySet()) {
                try { f.getValue().get(5, TimeUnit.MINUTES); }
                catch (Exception e) { check("case " + f.getKey() + ": " + (e.getCause() == null ? e : e.getCause()), false); }
            }
            some.shutdownNow();
        } finally {
            Files.deleteIfExists(script);
            Files.deleteIfExists(script.getParent());
        }
        System.out.println(failed == 0 ? "\nALL PASSED" : "\nFAILED: " + failed);
        System.exit(failed == 0 ? 0 : 1);
    }
}
