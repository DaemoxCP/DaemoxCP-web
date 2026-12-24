package org.daemoxcp.web.system;

import org.daemoxcp.web.util.Shell;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * MysqlReinstall: before the terminal menu installs MySQL again, the MySQL of before is stopped and renamed aside with
 * its databases, settings and certificates, nothing deleted; and the way back. A first installation, a reinstall, an
 * installation cut halfway (no database: nothing to keep), what is not as expected (refused before MySQL is stopped), a
 * MySQL that does not stop, a rename that fails (those before it put back), the way back and the way back of that, a
 * MySQL put back that does not start or answer (everything as it was), root's password of then, and what the panel's
 * list of the MySQL users is asked.
 *
 * Plain files in a folder of its own and a MySQL that is played: runs as any user.
 */
public class MysqlReinstallTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static Path root;
    static final String SUFFIX = ".before-reinstall-20261222T031400Z";

    static void reset() throws IOException {
        if (root != null) remove(root);
        root = Files.createTempDirectory("mysqlreinstall");
        Files.createDirectories(root.resolve("conf.d"));
        MysqlReinstall.tlsConfs = List.of(root.resolve("conf.d/panel-ssl.cnf").toString(), root.resolve("my.cnf.d/panel-ssl.cnf").toString());
        MysqlSslDir.dir = root.resolve("mysql/ssl");
        MysqlSocket.confDirs = List.of(root.resolve("conf.d").toString());
        MysqlSocket.myCnfs = List.of(root.resolve("my.cnf").toString());
        MysqlReinstall.dataDir = root.resolve("db/mysql");
        MysqlReinstall.rcScript = root.resolve("rc.d/mysql-server");
        Files.createDirectories(root.resolve("db"));
        MysqlReinstall.clock = Clock.fixed(Instant.parse("2026-12-22T03:14:00Z"), ZoneOffset.UTC);
        MysqlReinstall.ownFileSystem = p -> false;
        MysqlReinstall.users = (keep, back) -> { asked.add(keep + (back == null ? "" : " <- " + back)); return true; };
        MysqlReinstall.signIn = () -> running ? null : "SQLSTATE 08S01";
        MysqlReinstall.wait = Duration.ofMillis(200);
        MysqlReinstall.stopWait = Duration.ofMillis(200);
        MysqlReinstall.lookEveryMs = 10;
        MysqlReinstall.upFor = () -> Duration.ofDays(3);
        MysqlReinstall.runner = MysqlReinstallTest::service;
        said.clear(); asked.clear(); commands.clear();
        running = false; stops = true; starts = true; killed = false;
        noAnswer = false; noUser = false; emptiedNot = false;
        enabled = null; boot.clear();
    }

    /** The machine's MySQL, played: whether it runs, whether it stops and starts when told to; what was asked of it. */
    static boolean running, stops, starts, killed;
    /** pgrep that could not look; the user mysql not there; a data folder that could not be removed whole. */
    static boolean noAnswer, noUser, emptiedNot;
    /** mysql_enable in rc.conf, and each value it was given with whether MySQL's data folder was there then. */
    static String enabled;
    static final List<String> boot = new ArrayList<>();
    static final List<String> said = new ArrayList<>(), asked = new ArrayList<>(), commands = new ArrayList<>();

    static Shell.Result service(Duration timeout, String... cmd) {
        String c = String.join(" ", cmd);
        if (cmd[0].equals("/bin/rm")) {
            commands.add(c);
            if (emptiedNot) return new Shell.Result(1, "rm: Input/output error", false, List.of(cmd));
            try {
                if (Files.exists(Path.of(cmd[2]))) remove(Path.of(cmd[2]));
            } catch (IOException e) {
                return new Shell.Result(1, e.toString(), false, List.of(cmd));
            }
            return new Shell.Result(0, "", false, List.of(cmd));
        }
        if (cmd[0].equals("/usr/sbin/sysrc")) {
            // Not among the commands: how it changes is kept apart, with what was asked before it.
            if (cmd[1].equals("-n")) return new Shell.Result(enabled == null ? 1 : 0, enabled == null ? "sysrc: unknown variable 'mysql_enable'" : enabled + "\n", false, List.of(cmd));
            enabled = cmd[1].equals("-x") ? null : cmd[1].substring("mysql_enable=".length());
            boot.add(enabled + (Files.exists(MysqlReinstall.dataDir) ? " with a data folder" : " without a data folder"));
            return new Shell.Result(0, "", false, List.of(cmd));
        }
        if (cmd[0].equals("pgrep") && noAnswer) return new Shell.Result(3, "pgrep: Cannot get process list", false, List.of(cmd));
        if (cmd[0].equals("pgrep") && noUser && List.of(cmd).contains("-u")) return new Shell.Result(2, "pgrep: Unknown user `mysql'", false, List.of(cmd));
        if (cmd[0].equals("pgrep")) return new Shell.Result(running ? 0 : 1, running ? "4242\n" : "", false, List.of(cmd));
        if (cmd[0].equals("kill")) {
            commands.add(c);
            if (killed) running = false;
            return new Shell.Result(0, "", false, List.of(cmd));
        }
        switch (cmd[cmd.length - 1]) {
            case "onestop" -> { commands.add("stop"); if (stops) running = false; return new Shell.Result(stops ? 0 : 1, "", false, List.of(cmd)); }
            case "onestart" -> { commands.add("start"); if (starts) running = true; return new Shell.Result(starts ? 0 : 1, "", false, List.of(cmd)); }
            default -> throw new IllegalStateException(c);
        }
    }

    /** A MySQL with its data folder: its own folders, and these databases. */
    static void mysqlWith(String... databases) throws IOException {
        before();
        Files.createDirectories(root.resolve("rc.d"));
        Files.writeString(MysqlReinstall.rcScript, "#!/bin/sh\n");
        Files.setPosixFilePermissions(MysqlReinstall.rcScript, PosixFilePermissions.fromString("rwxr-xr-x"));
        for (String d : List.of("mysql", "performance_schema", "sys", "#innodb_redo", "#innodb_temp")) Files.createDirectories(MysqlReinstall.dataDir.resolve(d));
        Files.writeString(MysqlReinstall.dataDir.resolve("ibdata1"), "of before");
        for (String d : databases) {
            Files.createDirectories(MysqlReinstall.dataDir.resolve(d));
            Files.writeString(MysqlReinstall.dataDir.resolve(d).resolve("t.ibd"), d + "'s rows");
        }
        enabled = "YES";
        Files.writeString(root.resolve("my.cnf"), "[mysqld]\nmax_connections = 77\n!includedir " + root.resolve("conf.d") + "/\n");
        running = true;
    }

    /** What MysqlScript makes after prepare(): an empty MySQL, its my.cnf and its certificates. */
    static void installed(String... databases) throws IOException {
        for (String d : List.of("mysql", "sys")) Files.createDirectories(MysqlReinstall.dataDir.resolve(d));
        Files.writeString(MysqlReinstall.dataDir.resolve("ibdata1"), "new");
        for (String d : databases) Files.createDirectories(MysqlReinstall.dataDir.resolve(d));
        Files.writeString(root.resolve("my.cnf"), "[mysqld]\nmax_connections = 500\n");
        Files.createDirectories(MysqlSslDir.dir);
        Files.writeString(MysqlSslDir.dir.resolve("ca-cert.pem"), "new");
        running = true;
        enabled = "YES";
    }

    /** Every file under the root with its content, but the folders left empty. */
    static java.util.TreeMap<String, String> everything() throws IOException {
        java.util.TreeMap<String, String> m = new java.util.TreeMap<>();
        try (Stream<Path> s = Files.walk(root)) {
            for (Path p : s.toList()) m.put(root.relativize(p).toString(), Files.isRegularFile(p) ? Files.readString(p) : "/");
        }
        return m;
    }

    /** A sentence of the console up to its first value. */
    static String sentence(String key) {
        String text = org.daemoxcp.web.i18n.I18n.tr(key, java.util.Map.of("path", "\u0000"));
        return text.substring(0, Math.max(12, text.indexOf('\u0000')));
    }

    static void remove(Path p) throws IOException {
        try (Stream<Path> s = Files.walk(p)) {
            for (Path q : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(q);
        }
    }

    /** A MySQL of before as the panel leaves it: TLS required with a CRL, the CA, its list, a client certificate. */
    static void before() throws IOException {
        Files.writeString(root.resolve("conf.d/panel-ssl.cnf"), "[mysqld]\nrequire_secure_transport = ON\nssl_crl = " + MysqlSslDir.dir.resolve("ca-crl.pem") + "\n");
        Files.writeString(root.resolve("conf.d/panel-socket.cnf"), MysqlSocket.confText());
        Files.createDirectories(MysqlSslDir.dir.resolve("crl"));
        for (String f : List.of("ca-cert.pem", "ca-key.pem", "ca-crl.pem", "crl/index.txt", "client-cert.pem"))
            Files.writeString(MysqlSslDir.dir.resolve(f), f);
    }

    public static void main(String[] args) throws Exception {
        org.daemoxcp.web.i18n.I18n.setCurrent("en");
        Path sslBefore = MysqlSslDir.dir;
        try {
            System.out.println("== 1. The names ==");
            Clock c = Clock.fixed(Instant.parse("2026-12-22T03:14:00Z"), ZoneOffset.ofHours(1));
            check("the suffix in UTC: " + MysqlReinstall.suffix(c), MysqlReinstall.suffix(c).equals(SUFFIX));
            check("  it does not end in .cnf: MySQL's !includedir leaves it out", !("panel-ssl.cnf" + SUFFIX).endsWith(".cnf"));
            check("  a name is one of these and nothing else", MysqlReinstall.validSuffix(SUFFIX) && MysqlReinstall.validSuffix(RETURN)
                    && !MysqlReinstall.validSuffix(SUFFIX + "/..") && !MysqlReinstall.validSuffix("/../x") && !MysqlReinstall.validSuffix("") && !MysqlReinstall.validSuffix(null));
            check("a database's name from its folder's", MysqlReinstall.databaseName("my@002dshop").equals("my-shop") && MysqlReinstall.databaseName("shop").equals("shop"));

            System.out.println("\n== 2. A first installation ==");
            reset();
            java.util.Map<String, String> was = everything();
            check("nothing there: it goes on, nothing done to the files, no command", prepare() && everything().equals(was) && commands.isEmpty());
            check("  said: not installed yet", said("not installed yet") && !said("set aside"));

            System.out.println("\n== 3. MySQL installed again, with databases ==");
            reset();
            mysqlWith("shop", "my@002dblog");
            check("its databases, by name: " + MysqlReinstall.databases(), MysqlReinstall.databases().equals(List.of("my-blog", "shop")));
            check("it goes on, MySQL stopped", prepare() && !running && commands.equals(List.of("stop")));
            Path data = root.resolve("db/mysql" + SUFFIX), aside = root.resolve("mysql/ssl" + SUFFIX);
            check("  the data folder renamed whole, nothing deleted", !Files.exists(MysqlReinstall.dataDir) && Files.readString(data.resolve("shop/t.ibd")).equals("shop's rows")
                    && Files.readString(data.resolve("ibdata1")).equals("of before"));
            check("  my.cnf renamed beside it", !Files.exists(root.resolve("my.cnf")) && Files.readString(root.resolve("my.cnf" + SUFFIX)).contains("max_connections = 77"));
            check("  the TLS configuration renamed in its folder, its text as it was",
                    !Files.exists(root.resolve("conf.d/panel-ssl.cnf")) && Files.readString(root.resolve("conf.d/panel-ssl.cnf" + SUFFIX)).contains("require_secure_transport = ON"));
            check("  the certificates' folder renamed whole: the CA's key, its list, OpenSSL's database, the client certificate",
                    !Files.exists(MysqlSslDir.dir) && Files.isRegularFile(aside.resolve("ca-key.pem")) && Files.isRegularFile(aside.resolve("ca-crl.pem"))
                            && Files.isRegularFile(aside.resolve("crl/index.txt")) && Files.isRegularFile(aside.resolve("client-cert.pem")));
            check("  the socket's file left where it is", Files.readString(root.resolve("conf.d/panel-socket.cnf")).equals(MysqlSocket.confText()));
            check("  it does not start with the server any more, from before its data goes: " + boot, "NO".equals(enabled) && boot.equals(List.of("NO with a data folder")));
            check("  said: how many databases, where they are, how to have them back", said("with its 2 databases") && said(data.toString())
                    && said("java -jar daemoxcp-web.jar --mysql-back before-reinstall-20261222T031400Z"));
            check("  the list of users asked to follow, under the same name: " + asked, asked.equals(List.of(SUFFIX)));

            System.out.println("\n== 4. An installation cut halfway: no database, nothing to keep ==");
            reset();
            mysqlWith();
            check("it goes on, the data folder gone for MySQL to make it again", prepare() && !Files.exists(MysqlReinstall.dataDir) && !Files.exists(root.resolve("db/mysql" + SUFFIX)));
            check("  its certificates set aside, my.cnf left for the script", Files.exists(aside()) && Files.exists(root.resolve("my.cnf")));
            check("  said: no database here", said("No database here") && !said("--mysql-back"));

            System.out.println("\n== 5. Refused: nothing changes, MySQL keeps running ==");
            refused("a name already taken", () -> Files.createDirectories(aside()), "there already");
            refused("a link in place of the data folder", () -> {
                Files.move(MysqlReinstall.dataDir, root.resolve("elsewhere"));
                Files.createSymbolicLink(MysqlReinstall.dataDir, root.resolve("elsewhere"));
            }, "is not a folder");
            refused("a link in place of the certificates' folder", () -> {
                Files.move(MysqlSslDir.dir, root.resolve("elsewhere"));
                Files.createSymbolicLink(MysqlSslDir.dir, root.resolve("elsewhere"));
            }, "is not a folder");
            refused("a folder in place of the TLS configuration", () -> {
                Files.delete(root.resolve("conf.d/panel-ssl.cnf"));
                Files.createDirectories(root.resolve("conf.d/panel-ssl.cnf"));
            }, "not a regular file");
            refused("a data folder that is a file system of its own", () -> MysqlReinstall.ownFileSystem = p -> true, "file system of its own");

            System.out.println("\n== 6. MySQL does not stop ==");
            reset();
            mysqlWith("shop");
            stops = false;
            was = everything();
            check("it does not go on, not a file touched, MySQL running", !prepare() && everything().equals(was) && running && commands.equals(List.of("stop", "kill -TERM 4242")));
            check("  said: it is still stopping, what to do; no list asked", said("4242") && said("has not stopped") && asked.isEmpty());

            reset();
            mysqlWith("shop");
            MysqlReinstall.runner = (t, cmd) -> {
                if (cmd[cmd.length - 1].equals("onestop")) new Thread(() -> {
                    try { Thread.sleep(100); } catch (InterruptedException e) { return; }
                    running = false;
                }).start();
                return cmd[cmd.length - 1].equals("onestop") ? new Shell.Result(1, "", true, List.of(cmd)) : service(t, cmd);
            };
            MysqlReinstall.stopWait = Duration.ofSeconds(20);
            check("one that writes for a long time before it stops, longer than rc's command: waited for, then set aside", prepare()
                    && Files.exists(root.resolve("db/mysql" + SUFFIX)));

            for (String when : List.of("before", "after it is told to stop")) {
                reset();
                mysqlWith("shop");
                was = everything();
                if (when.equals("before")) noAnswer = true;
                else MysqlReinstall.runner = (t, cmd) -> {
                    if (cmd[cmd.length - 1].equals("onestop")) noAnswer = true;
                    return service(t, cmd);
                };
                check("whether it runs cannot be told, " + when + ": it does not go on, not a file touched", !prepare() && everything().equals(was)
                        && !Files.exists(root.resolve("db/mysql" + SUFFIX)) && said("pgrep: exit 3"));
            }

            // A new server: pgrep does not know the user mysql, and the installation must go on
            reset();
            before();
            noUser = true;
            check("a new server, without the user mysql: nothing set aside, the installation goes on", prepare() && commands.isEmpty()
                    && !Files.exists(root.resolve("db/mysql" + SUFFIX)) && !said("could not"));
            for (boolean ran : new boolean[] {false, true}) {
                reset();
                mysqlWith("shop");
                running = ran;
                noUser = true;
                check("the user mysql is not there, " + (ran ? "a mysqld runs: stopped, then" : "no mysqld:") + " set aside", prepare() && !running
                        && Files.exists(root.resolve("db/mysql" + SUFFIX)) && !Files.exists(MysqlReinstall.dataDir));
            }

            System.out.println("\n== 6b. What changes while it stops ==");
            reset();
            mysqlWith();
            MysqlReinstall.runner = (t, cmd) -> {
                if (cmd[cmd.length - 1].equals("onestop")) {
                    try {
                        Files.createDirectories(MysqlReinstall.dataDir.resolve("made_meanwhile"));
                        Files.writeString(MysqlReinstall.dataDir.resolve("made_meanwhile/t.ibd"), "rows");
                    } catch (IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                }
                return service(t, cmd);
            };
            check("no database when looked at first, one made before it stopped: set aside, not deleted", prepare()
                    && Files.readString(root.resolve("db/mysql" + SUFFIX + "/made_meanwhile/t.ibd")).equals("rows") && commands.equals(List.of("stop")));
            for (boolean tables : new boolean[] {true, false}) {
                reset();
                mysqlWith();
                emptiedNot = true;
                was = everything();
                if (!tables) MysqlReinstall.runner = (t, cmd) -> {
                    if (cmd[0].equals("/bin/rm")) {
                        try {
                            remove(MysqlReinstall.dataDir.resolve("mysql"));
                        } catch (IOException e) {
                            throw new java.io.UncheckedIOException(e);
                        }
                    }
                    return service(t, cmd);
                };
                boolean on = prepare();
                if (tables) check("an empty MySQL that cannot be removed: everything back, MySQL running, at the server's start as before", !on && everything().equals(was) && running && "YES".equals(enabled));
                else check("  removed in part, its own tables gone: MySQL left off, now and at the server's start, and said", !on && !running && "NO".equals(enabled)
                        && Files.exists(MysqlSslDir.dir) && said(sentence("console.mysql.staysOff")));
            }

            reset();
            mysqlWith("shop");
            stops = false;
            killed = true;
            check("one still starting has no pid file for rc: asked by its process, then set aside", prepare() && commands.equals(List.of("stop", "kill -TERM 4242"))
                    && Files.exists(root.resolve("db/mysql" + SUFFIX)));

            reset();
            mysqlWith("shop");
            Files.delete(MysqlReinstall.rcScript);
            killed = true;
            check("its package gone while it ran: stopped by its process before its data is moved (" + commands + ")", prepare() && !running && commands.equals(List.of("kill -TERM 4242"))
                    && Files.exists(root.resolve("db/mysql" + SUFFIX)));
            reset();
            mysqlWith("shop");
            Files.delete(MysqlReinstall.rcScript);
            check("  one that does not stop: nothing moved", !prepare() && running && Files.exists(MysqlReinstall.dataDir.resolve("shop")) && !Files.exists(root.resolve("db/mysql" + SUFFIX)));

            reset();
            mysqlWith("shop");
            Files.delete(MysqlReinstall.rcScript);
            killed = true;
            MysqlReinstall.Mover asItWas = MysqlReinstall.mover;
            MysqlReinstall.mover = (from, to) -> { throw new java.nio.file.AccessDeniedException(from.toString()); };
            boolean moved = prepare();
            MysqlReinstall.mover = asItWas;
            check("  its data not movable then: said that it is off, and that it cannot be started as it was", !moved && !running && said("without its package") && Files.exists(MysqlReinstall.dataDir.resolve("shop")));

            System.out.println("\n== 7. A rename fails: those before it put back, MySQL started again ==");
            reset();
            mysqlWith("shop");
            was = everything();
            MysqlReinstall.Mover keepMover = MysqlReinstall.mover;
            MysqlReinstall.mover = (from, to) -> {
                if (from.equals(MysqlReinstall.dataDir)) throw new java.nio.file.AccessDeniedException(from.toString());
                keepMover.move(from, to);
            };
            boolean went = prepare();
            MysqlReinstall.mover = keepMover;
            check("it does not go on, every file where it was, MySQL running again", !went && everything().equals(was) && running && commands.equals(List.of("stop", "start")));
            check("  it starts with the server as before: " + boot, "YES".equals(enabled) && boot.equals(List.of("NO with a data folder", "YES with a data folder")));
            check("  said why; no list asked", said("could not be set aside") && said("AccessDenied") && asked.isEmpty());

            System.out.println("\n== 8. The way back ==");
            reset();
            mysqlWith("shop");
            was = everything();
            prepare();
            installed("new_one");
            MysqlReinstall.clock = Clock.fixed(Instant.parse("2026-12-22T05:00:00Z"), ZoneOffset.UTC);
            check("one to put back, with its databases: " + MysqlReinstall.available(), MysqlReinstall.available().size() == 1
                    && MysqlReinstall.available().get(0).suffix().equals(SUFFIX) && MysqlReinstall.available().get(0).databases().equals(List.of("shop")));
            java.util.Map<String, String> second = everything();
            clear();
            String why = MysqlReinstall.putBack(SUFFIX, said::add);
            check("put back (" + why + "), MySQL stopped and started", why == null && running && commands.equals(List.of("stop", "start")));
            check("  it starts with the server again, once its data is there: " + boot, "YES".equals(enabled) && boot.get(boot.size() - 1).equals("YES with a data folder"));
            java.util.TreeMap<String, String> now = everything();
            now.keySet().removeIf(k -> k.contains(RETURN));
            check("  every file as it was before the installation", now.equals(was));
            check("  the MySQL of the meantime set aside in its turn, and said how to have it back", MysqlReinstall.available().size() == 1
                    && MysqlReinstall.available().get(0).suffix().equals(RETURN) && MysqlReinstall.available().get(0).databases().equals(List.of("new_one"))
                    && said("--mysql-back before-return-20261222T050000Z"));
            check("  the list of users: the one of now kept, the one of then back: " + asked, asked.equals(List.of(RETURN + " <- " + SUFFIX)));
            MysqlReinstall.clock = Clock.fixed(Instant.parse("2026-12-22T06:00:00Z"), ZoneOffset.UTC);
            why = MysqlReinstall.putBack(RETURN, said::add);
            now = everything();
            now.keySet().removeIf(k -> k.contains(".before-return-20261222T060000Z") || k.contains(SUFFIX));
            second.keySet().removeIf(k -> k.contains(SUFFIX));
            // The panel's folder of settings is named by my.cnf again, as at every start.
            now.computeIfPresent("my.cnf", (k, v) -> v.contains("!includedir") ? second.get(k) : v);
            check("and back again (" + why + "): the MySQL of the meantime as it was", why == null && now.equals(second));

            System.out.println("\n== 9. The way back does not work: everything as it was ==");
            for (String what : List.of("does not start", "does not answer", "does not stop")) {
                reset();
                mysqlWith("shop");
                prepare();
                installed("new_one");
                clear();
                MysqlReinstall.clock = Clock.fixed(Instant.parse("2026-12-22T05:00:00Z"), ZoneOffset.UTC);
                java.util.Map<String, String> meantime = everything();
                int[] starting = {0};
                if (what.equals("does not stop")) stops = false;
                if (what.equals("does not answer")) MysqlReinstall.signIn = () -> "SQLSTATE 08S01";
                if (what.equals("does not start")) MysqlReinstall.runner = (t, cmd) -> {
                    if (cmd[cmd.length - 1].equals("onestart") && starting[0]++ == 0) return new Shell.Result(1, "mysqld: broken", false, List.of(cmd));
                    return service(t, cmd);
                };
                why = MysqlReinstall.putBack(SUFFIX, said::add);
                now = everything();
                if (now.get("my.cnf") != null) now.computeIfPresent("my.cnf", (k, v) -> v.contains("!includedir") ? meantime.get(k) : v);
                check("MySQL " + what + ": said (" + why + "), every file where it was, MySQL running, no list asked",
                        why != null && (what.equals("does not stop") ? why.contains("4242") && !why.contains("as it was before") : why.endsWith("Everything is as it was before.")) && now.equals(meantime) && running && asked.isEmpty() && "YES".equals(enabled));
            }
            // The one put back does not answer and does not stop: its files are not moved under it.
            reset();
            mysqlWith("shop");
            prepare();
            installed("new_one");
            clear();
            MysqlReinstall.clock = Clock.fixed(Instant.parse("2026-12-22T05:00:00Z"), ZoneOffset.UTC);
            MysqlReinstall.signIn = () -> { stops = false; return "SQLSTATE 08S01"; };
            why = MysqlReinstall.putBack(SUFFIX, said::add);
            check("it does not answer and does not stop: left where it is, the other whole and named (" + why + ")", why != null && why.contains("db/mysql" + RETURN) && !why.contains("as it was before")
                    && Files.exists(MysqlReinstall.dataDir.resolve("shop/t.ibd")) && Files.isDirectory(root.resolve("db/mysql" + RETURN + "/new_one")));
            check("a name that is not there, or not a name", MysqlReinstall.putBack(".before-reinstall-20200101T000000Z", said::add) != null
                    && MysqlReinstall.putBack("/../../etc", said::add) != null && MysqlReinstall.putBack(null, said::add) != null);

            System.out.println("\n== 10. Root's password of then ==");
            reset();
            mysqlWith("shop");
            prepare();
            installed();
            clear();
            MysqlReinstall.clock = Clock.fixed(Instant.parse("2026-12-22T05:00:00Z"), ZoneOffset.UTC);
            MysqlReinstall.tmp = Files.createDirectories(root.resolve("tmp"));
            MysqlReinstall.mysqlGroup = new String(new ProcessBuilder("id", "-gn").start().getInputStream().readAllBytes()).strip();
            Path once = root.resolve("conf.d/panel-root-password-once.cnf");
            String[] seen = {null, null, null};
            MysqlReinstall.runner = (t, cmd) -> {
                if (cmd[cmd.length - 1].equals("onestart") && Files.exists(once)) {
                    try {
                        seen[0] = Files.readString(once);
                        Path sql = Path.of(seen[0].replaceAll("(?s).*init_file = (\\S+).*", "$1"));
                        seen[1] = Files.readString(sql);
                        seen[2] = PosixFilePermissions.toString(Files.getPosixFilePermissions(sql)) + " " + PosixFilePermissions.toString(Files.getPosixFilePermissions(sql.getParent()));
                    } catch (IOException e) {
                        seen[1] = e.toString();
                    }
                }
                return service(t, cmd);
            };
            MysqlReinstall.signIn = () -> seen[1] == null ? MysqlReinstall.DENIED + ", SQLSTATE 28000" : null;
            why = MysqlReinstall.putBack(SUFFIX, said::add);
            check("root given the panel's password at one start (" + why + "): " + commands, why == null && commands.subList(0, 4).equals(List.of("stop", "start", "stop", "start")) && running);
            check("  by a file that only MySQL's group reads and only root changes, in a folder of its own: " + seen[2], seen[1] != null && seen[1].startsWith("ALTER USER 'root'@'localhost' IDENTIFIED WITH caching_sha2_password BY '")
                    && "rw-r----- rwx--x---".equals(seen[2]));
            try (Stream<Path> left = Files.list(MysqlReinstall.tmp)) {
                check("  the file and the setting gone at once", !Files.exists(once) && left.findAny().isEmpty());
            }
            check("  the MySQL of the meantime, without databases, not kept", MysqlReinstall.available().isEmpty());

            Path left = Files.createDirectories(MysqlReinstall.tmp.resolve("mysql-back.left"));
            Files.writeString(left.resolve("root.sql"), "ALTER USER");
            Files.writeString(once, "[mysqld]\ninit_file = " + left.resolve("root.sql") + "\n");
            MysqlReinstall.leftoversAtBoot();
            check("left by a power cut: both gone at the panel's start", !Files.exists(once) && !Files.exists(left));
            Path young = Files.createDirectories(MysqlReinstall.tmp.resolve("mysql-back.123")), old = Files.createDirectories(MysqlReinstall.tmp.resolve("mysql-back.456"));
            for (Path p : List.of(young, old)) Files.writeString(p.resolve("root.sql"), "ALTER USER");
            Files.setLastModifiedTime(old, java.nio.file.attribute.FileTime.from(Instant.now().minus(Duration.ofHours(1))));
            MysqlReinstall.leftoversAtBoot();
            check("  left before a setting named it: gone too, one being used now left", !Files.exists(old) && Files.exists(young));
            Files.setLastModifiedTime(young, java.nio.file.attribute.FileTime.from(Instant.now().minus(Duration.ofMinutes(3))));
            MysqlReinstall.upFor = () -> null;
            MysqlReinstall.leftoversAtBoot();
            check("  three minutes old, how long the server has been up not known: left", Files.exists(young));
            MysqlReinstall.upFor = () -> Duration.ofMinutes(2);
            Path since = Files.createDirectories(MysqlReinstall.tmp.resolve("mysql-back.789"));
            MysqlReinstall.leftoversAtBoot();
            check("  of before the server started, two minutes ago: gone at once, one of after left", !Files.exists(young) && Files.exists(since));
            Path other = Files.createDirectories(root.resolve("elsewhere"));
            Files.writeString(other.resolve("root.sql"), "not the panel's");
            Files.writeString(once, "[mysqld]\ninit_file = " + other.resolve("root.sql") + "\n");
            MysqlReinstall.leftoversAtBoot();
            check("  a file elsewhere is not touched", !Files.exists(once) && Files.exists(other.resolve("root.sql")));

            System.out.println("\n== 11. What the panel's list of users is asked ==");
            JSONObject first = WorkPart.mysqlUsersAsk(null, "A", null);
            check("a new MySQL: the list of now kept, none put back", first.similar(new JSONObject().put("keep", "A")));
            check("  put back before the panel took the first: nothing to do", WorkPart.mysqlUsersAsk(first, "B", "A") == null);
            check("  another put back: the list is still the first one's", WorkPart.mysqlUsersAsk(first, "B", "C").similar(new JSONObject().put("keep", "A").put("back", "C")));
            check("  put back, nothing asked before", WorkPart.mysqlUsersAsk(null, "B", "A").similar(new JSONObject().put("keep", "B").put("back", "A")));
        } finally {
            MysqlSslDir.dir = sslBefore;
            if (root != null) remove(root);
        }

        System.out.println("\n" + (failed == 0 ? "ALL GREEN" : failed + " CHECKS FAILED"));
        System.exit(failed == 0 ? 0 : 1);
    }

    static final String RETURN = ".before-return-20261222T050000Z";

    static Path aside() { return root.resolve("mysql/ssl" + SUFFIX); }

    static boolean prepare() { return MysqlReinstall.prepare(said::add); }

    static boolean said(String part) { return said.stream().anyMatch(l -> l.contains(part)); }

    static void clear() { said.clear(); asked.clear(); commands.clear(); }

    interface Mistake { void make() throws IOException; }

    /** A MySQL with a database and something that is not as expected: refused before anything, before MySQL is stopped. */
    static void refused(String what, Mistake mistake, String why) throws IOException {
        reset();
        mysqlWith("shop");
        mistake.make();
        java.util.Map<String, String> was = everything();
        boolean went = prepare();
        check(what + ": refused, not a file touched, MySQL not stopped", !went && everything().equals(was) && running && commands.isEmpty() && asked.isEmpty());
        check("  said: " + said.get(said.size() - 1).strip(), said(why) && said("nothing was changed"));
    }
}
