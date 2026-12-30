package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.util.Shell;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * MySQL installed again from the terminal menu (Maintenance; MysqlScript then makes a new CA and a new server certificate):
 * what the MySQL of before had is set aside, and can be put back.
 *
 * <p>Renamed in their own folders with the time (UTC), nothing deleted:
 * <ul>
 *   <li>the databases: MySQL's data folder, when it holds any. Until 23/12/2026 it was deleted at once, even when MySQL
 *       had not stopped: one wrong choice in the menu lost every site's data for good. With it MySQL's my.cnf, which
 *       MysqlScript writes again;</li>
 *   <li>the TLS configuration of the MySQL page ({@code conf.d/panel-ssl.cnf}): it names the list of revoked
 *       certificates of the CA of before, and a list of another CA at a restart turns TLS off (measured, MysqlCrl).
 *       Its {@code require_secure_transport} was set for the users of before, which go with the data. The new name
 *       does not end in {@code .cnf}, and MySQL's {@code !includedir} reads only those;</li>
 *   <li>the certificates' folder: the CA and its key, its list of revoked certificates with OpenSSL's database, the
 *       client certificates, all of the CA of before. MysqlScript makes the folder again;</li>
 *   <li>the panel's list of the MySQL users, kept by the work part under the same name (WorkTables.swapMysqlUsers).</li>
 * </ul>
 * A data folder without databases (a first installation cut halfway) has nothing to keep, and is emptied. The socket's
 * file ({@code conf.d/panel-socket.cnf}) stays: once MysqlScript has written my.cnf again, MysqlSocket puts its
 * {@code !includedir} line back and MySQL answers on its own socket again (SitePhp.mysqlToJails). So the new MySQL
 * starts as on a first installation: only from this machine, TLS offered and not required.
 *
 * <p>From the moment it is set aside until the new one has its root's password (MysqlScript) MySQL does not start with
 * the server ({@code mysql_enable=NO}): after a power cut in between, FreeBSD's rc would make an empty MySQL by itself,
 * whose root has no password.
 *
 * <p>Everything is checked before MySQL is stopped (a link in place of a file or of a folder is refused), and if a
 * rename fails those before it are put back and MySQL is started again: either all is set aside or nothing is. A MySQL
 * that does not stop is left as it is.
 *
 * <p>The way back, {@code java -jar daemoxcp-web.jar --mysql-back <name>} ({@link #putBack}): the MySQL of now set aside
 * in its turn, the one of before renamed back, started, and signed in to with the panel's password; if it does not
 * answer, everything as it was. What is set aside by a way back can be put back in the same way.
 */
public final class MysqlReinstall {

    private static final Logger LOGGER = Logger.getLogger(MysqlReinstall.class.getName());

    private MysqlReinstall() {}

    /** The command of the way back (Main). */
    public static final String FLAG = "--mysql-back";

    /** Where things are, and the rename; tests point them elsewhere. */
    static List<String> tlsConfs = MysqlCrl.CONF_PATHS;
    static Path dataDir = Path.of("/var/db/mysql");
    static Path rcScript = Path.of("/usr/local/etc/rc.d/mysql-server");
    interface Mover { void move(Path from, Path to) throws IOException; }
    // A rename in the same folder: atomic, and a link is moved as a link, never followed.
    static Mover mover = (from, to) -> Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
    static Path sslDir() { return MysqlSslDir.dir; }
    static Clock clock = Clock.systemUTC();
    interface Runner { Shell.Result run(Duration timeout, String... cmd); }
    static Runner runner = Shell::run;
    /** A data folder that is a file system of its own cannot be renamed. */
    static Predicate<Path> ownFileSystem = MysqlReinstall::mounted;
    /** MySQL signed in to as root with the panel's password: null, or why not. */
    interface SignIn { String why(); }
    static SignIn signIn = MysqlReinstall::rootSignsIn;
    /** How long a MySQL put back is waited for: it may have a crash to recover from. */
    static Duration wait = Duration.ofMinutes(5);
    /** How long one told to stop is waited for: with much in memory it writes to the disk for a long time first. */
    static Duration stopWait = Duration.ofMinutes(30);
    /** The pause between two looks at it. */
    static long lookEveryMs = 1000;
    /** The panel's list of the MySQL users: kept under the first name, and the one of the second put back (or none). */
    interface Users { boolean ask(String keep, String back); }
    static Users users = (keep, back) -> org.daemoxcp.web.Main.dbManager.mysqlUsersFollow(keep, back);

    static final Pattern SUFFIX = Pattern.compile("\\.before-(?:reinstall|return)-[0-9]{8}T[0-9]{6}Z");
    /** MySQL's own folders in the data folder; those of InnoDB start with #. */
    private static final List<String> OWN = List.of("mysql", "performance_schema", "sys");

    private static String stamp(Clock c) {
        return DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").format(c.instant().atZone(ZoneOffset.UTC));
    }

    /** The suffix of what is set aside: {@code .before-reinstall-20261222T031400Z}. Pure. */
    static String suffix(Clock c) { return ".before-reinstall-" + stamp(c); }

    /** A name of the ones set aside, as {@link #available} gives it. Pure. */
    public static boolean validSuffix(String s) { return s != null && SUFFIX.matcher(s).matches(); }

    private static Path aside(Path p, String suffix) { return p.resolveSibling(p.getFileName() + suffix); }

    private static boolean there(Path p) { return Files.exists(p, LinkOption.NOFOLLOW_LINKS); }

    private static boolean mounted(Path p) {
        try {
            return !Files.getFileStore(p).name().equals(Files.getFileStore(p.toAbsolutePath().getParent()).name());
        } catch (IOException e) {
            return false;
        }
    }

    /** The databases in the data folder of now, by name; none when there is no data folder. A link in its place throws. */
    public static List<String> databases() throws IOException { return databases(dataDir); }

    static List<String> databases(Path data) throws IOException {
        List<String> out = new ArrayList<>();
        if (!there(data)) return out;
        // A link to a folder elsewhere may hold databases: it is not taken for an empty one.
        if (!Files.isDirectory(data, LinkOption.NOFOLLOW_LINKS)) throw new IOException(data + " is not a folder");
        try (DirectoryStream<Path> s = Files.newDirectoryStream(data)) {
            for (Path p : s) {
                String n = p.getFileName().toString();
                if (n.startsWith("#") || n.startsWith(".") || OWN.contains(n) || !Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) continue;
                out.add(databaseName(n));
            }
        }
        out.sort(Comparator.naturalOrder());
        return out;
    }

    /** A database's name from its folder's: MySQL writes the other characters as @ and four hexadecimal digits. Pure. */
    static String databaseName(String folder) {
        Matcher m = Pattern.compile("@([0-9a-f]{4})").matcher(folder);
        StringBuilder b = new StringBuilder();
        while (m.find()) m.appendReplacement(b, Matcher.quoteReplacement(String.valueOf((char) Integer.parseInt(m.group(1), 16))));
        return m.appendTail(b).toString();
    }

    /** What there is of a MySQL, checked: a link, or a folder in place of a file, throws. With its data and my.cnf or not. */
    private static List<Path> parts(boolean data) throws IOException {
        List<Path> out = new ArrayList<>();
        List<Path> files = new ArrayList<>(), folders = new ArrayList<>();
        for (String c : tlsConfs) files.add(Path.of(c));
        if (data) for (String c : MysqlSocket.myCnfs) files.add(Path.of(c));
        folders.add(sslDir());
        if (data) folders.add(dataDir);
        for (Path p : files) {
            if (!there(p)) continue;
            if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) throw new IOException(p + " is not a regular file");
            out.add(p);
        }
        for (Path p : folders) {
            if (!there(p)) continue;
            if (!Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) throw new IOException(p + " is not a folder");
            out.add(p);
        }
        if (data && out.contains(dataDir) && ownFileSystem.test(dataDir)) throw new IOException(I18n.tr("console.mysql.ownFileSystem", Map.of("path", dataDir.toString())));
        return out;
    }

    /** The renames that set aside what there is now under the suffix; throws when something is not as expected. */
    private static List<Path[]> plan(String suffix, boolean data) throws IOException {
        List<Path[]> moves = new ArrayList<>();
        for (Path p : parts(data)) moves.add(new Path[] {p, aside(p, suffix)});
        for (Path[] m : moves) if (there(m[1])) throw new IOException(m[1] + " is there already");
        return moves;
    }

    /** All the renames, or none: when one fails those before it are put back, and it throws. */
    private static void move(List<Path[]> moves) throws IOException {
        List<Path[]> done = new ArrayList<>();
        try {
            for (Path[] m : moves) {
                mover.move(m[0], m[1]);
                done.add(m);
            }
        } catch (IOException e) {
            reversed(done);
            throw e;
        }
    }

    /** The renames taken back, the last first. */
    private static void reversed(List<Path[]> done) {
        for (int i = done.size() - 1; i >= 0; i--) {
            try {
                mover.move(done.get(i)[1], done.get(i)[0]);
            } catch (IOException back) {
                LOGGER.severe("[MysqlReinstall] " + done.get(i)[1] + " NOT put back as " + done.get(i)[0] + ": " + back.getMessage());
            }
        }
    }

    private static List<String> said(List<Path[]> moves) {
        List<String> lines = new ArrayList<>();
        for (Path[] m : moves) lines.add(m[0] + " -> " + m[1]);
        return lines;
    }

    private static String error(Shell.Result r) { return r.timedOut() ? "timeout" : "exit " + r.exitCode(); }

    /**
     * The server's own MySQL, by its process: rc's status looks for its pid file, which MySQL writes only once it has
     * started, so one that is recovering from a crash is "not running" there, and its data must not be moved.
     */
    private static boolean running() throws IOException { return pid() != null; }

    /** The same, true when it could not be told. */
    private static boolean mayRun() {
        try {
            return running();
        } catch (IOException e) {
            return true;
        }
    }

    /**
     * Its process, null when there is none. pgrep answers 1 for "none"; anything else is no answer, and it throws: nothing
     * is moved then. It answers 2 when there is no user mysql, as on every new server: it is looked for under any user
     * then (24/12/2026, seen on the VM: the first installation of MySQL refused to start).
     */
    private static String pid() throws IOException {
        Shell.Result r = runner.run(Duration.ofMinutes(1), "pgrep", "-j", "none", "-u", "mysql", "-x", "mysqld");
        if (!r.timedOut() && r.exitCode() == 2) r = runner.run(Duration.ofMinutes(1), "pgrep", "-j", "none", "-x", "mysqld");
        String first = r.outputTrim().lines().findFirst().orElse("").strip();
        if (r.success() && first.matches("[0-9]{1,9}")) return first;
        if (!r.timedOut() && r.exitCode() == 1 && first.isEmpty()) return null;
        throw new IOException(I18n.tr("console.mysql.notKnown", Map.of("error", error(r))));
    }

    /**
     * MySQL stopped: null, or why not, with what to do: once told to stop it goes on stopping by itself, and "nothing was
     * changed" would leave a server without MySQL (23/12/2026). One that has not finished starting has no pid file for rc:
     * asked by its process.
     */
    private static String stopped(Consumer<String> say) {
        if (Files.isExecutable(rcScript)) service("onestop", say);
        long start = System.nanoTime(), until = start + stopWait.toNanos(), minutes = 0;
        String told = null;
        while (true) {
            String left;
            try {
                left = pid();
                if (left == null) return null;
            } catch (IOException e) {
                left = told;
                if (System.nanoTime() > until || left == null) return e.getMessage();
            }
            if (!left.equals(told)) runner.run(Duration.ofSeconds(10), "kill", "-TERM", told = left);
            if (System.nanoTime() > until || !paused(lookEveryMs)) return I18n.tr("console.mysql.stillStopping", Map.of("pid", left));
            long now = (System.nanoTime() - start) / 60_000_000_000L;
            if (now > minutes) say.accept(I18n.trn("console.mysql.stoppingStill", minutes = now, Map.of()));
        }
    }

    /** Started again as it was found: at the server's start, and now if it was running. */
    private static void asFound(String boot, boolean ran, Consumer<String> say) {
        startWithServer(boot);
        if (ran) service("onestart", say);
    }

    /** Whether MySQL starts with the server, as rc.conf says it; null when it does not say. */
    private static String startsWithServer() {
        Shell.Result r = runner.run(Duration.ofSeconds(20), SYSRC, "-n", "mysql_enable");
        return r.success() && r.outputTrim().matches("[A-Za-z0-9]{1,8}") ? r.outputTrim() : null;
    }

    private static void startWithServer(String value) {
        if (value == null) runner.run(Duration.ofSeconds(20), SYSRC, "-x", "mysql_enable");
        else runner.run(Duration.ofSeconds(20), SYSRC, "mysql_enable=" + value);
    }

    private static final String SYSRC = "/usr/sbin/sysrc";

    private static boolean paused(long ms) {
        try {
            Thread.sleep(ms);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static Shell.Result service(String what, Consumer<String> say) {
        // onestop and onestart: whatever mysql_enable says
        Shell.Result r = runner.run(Duration.ofMinutes(10), "/usr/sbin/service", "mysql-server", what);
        if (!r.outputTrim().isEmpty()) say.accept(r.outputTrim());
        return r;
    }

    /**
     * Before MysqlScript installs MySQL: the MySQL of before stopped and set aside, a data folder without databases
     * emptied. False when the installation must not go on: then everything is as it was, and it has been said why.
     */
    public static synchronized boolean prepare(Consumer<String> say) {
        String suffix = suffix(clock);
        List<Path[]> moves;
        List<String> databases;
        try {
            databases = databases();
            moves = plan(suffix, !databases.isEmpty());
        } catch (IOException e) {
            say.accept(I18n.tr("console.mysql.asideNot"));
            say.accept("  | " + e.getMessage());
            return false;
        }
        boolean ran;
        try {
            ran = running();
        } catch (IOException e) {
            say.accept(I18n.tr("console.mysql.asideNot"));
            say.accept("  | " + e.getMessage());
            return false;
        }
        if (!ran) {
            // A MySQL not installed yet, or not running, has nothing to stop: until 22/12/2026 the first installation of
            // a new server showed rc's "mysql-server does not exist" and a warning.
            say.accept(I18n.tr(Files.isExecutable(rcScript) ? "console.mysql.notRunning" : "console.mysql.notInstalledYet"));
        } else {
            // Also one whose package is gone while it runs (pkg does not stop a service): it is stopped by its process.
            say.accept(I18n.tr("console.mysql.stopping"));
            String why = stopped(say);
            if (why != null) {
                say.accept(I18n.tr("console.mysql.notStopped", Map.of("error", why)));
                return false;
            }
        }
        boolean known = Files.isExecutable(rcScript);
        String boot = known ? startsWithServer() : null;
        if (known) startWithServer("NO");
        try {
            // Looked at again now that nobody writes in it: a database may have been made meanwhile.
            databases = databases();
            moves = plan(suffix, !databases.isEmpty());
            move(moves);
        } catch (IOException e) {
            say.accept(I18n.tr("console.mysql.asideNot"));
            say.accept("  | " + e);
            if (known) asFound(boot, ran, say);
            else if (ran) say.accept(I18n.tr("console.mysql.offNoPackage", Map.of("path", dataDir.toString())));
            return false;
        }
        if (databases.isEmpty() && there(dataDir) && !emptied(say)) {
            // Back as it was, and started again only if MySQL's own tables are still there: without them rc would make an
            // empty MySQL whose root has no password.
            reversed(moves);
            if (known && Files.isDirectory(dataDir.resolve("mysql"), LinkOption.NOFOLLOW_LINKS)) asFound(boot, ran, say);
            else say.accept(I18n.tr("console.mysql.staysOff", Map.of("path", dataDir.toString())));
            return false;
        }
        for (String l : said(moves)) LOGGER.info("[MysqlReinstall] DONE: set aside before MySQL is installed again: " + l);
        if (!databases.isEmpty()) {
            say.accept(I18n.trn("console.mysql.databasesAside", databases.size(), Map.of("path", aside(dataDir, suffix).toString(), "command", command(suffix))));
        } else if (!moves.isEmpty()) {
            say.accept(I18n.tr("console.mysql.aside"));
        }
        for (String l : said(moves)) say.accept("  | " + l);
        say.accept(I18n.tr("console.mysql.clearingUsers"));
        if (!users.ask(suffix, null)) say.accept(I18n.tr("console.mysql.usersNot"));
        return true;
    }

    /** A data folder without databases (an installation cut halfway): emptied, for MySQL to make it from the beginning. */
    private static boolean emptied(Consumer<String> say) {
        say.accept(I18n.tr("console.mysql.cleaning"));
        Shell.Result removed = runner.run(Duration.ofMinutes(30), "/bin/rm", "-rf", dataDir.toString());
        String left = null;
        if (there(dataDir)) {
            // A file system of its own stays, empty: that is what is needed.
            try (DirectoryStream<Path> s = Files.newDirectoryStream(dataDir)) {
                if (s.iterator().hasNext()) left = removed.outputTrim().isEmpty() ? error(removed) : removed.outputTrim();
            } catch (IOException e) {
                left = e.toString();
            }
        }
        say.accept(left == null ? I18n.tr("console.mysql.cleaned") : I18n.tr("console.mysql.notCleaned", Map.of("error", left)));
        return left == null;
    }

    /** What to write to put the MySQL of a name back. */
    public static String command(String suffix) { return "java -jar daemoxcp-web.jar " + FLAG + " " + suffix.substring(1); }

    /** One of the MySQL set aside: its name for the command, where its data is, its databases. */
    public record Aside(String suffix, Path data, List<String> databases) {}

    /** Those that can be put back, the newest first. */
    public static List<Aside> available() throws IOException {
        List<Aside> out = new ArrayList<>();
        Path parent = dataDir.getParent();
        if (parent == null || !Files.isDirectory(parent)) return out;
        String name = dataDir.getFileName().toString();
        try (DirectoryStream<Path> s = Files.newDirectoryStream(parent)) {
            for (Path p : s) {
                String n = p.getFileName().toString();
                if (!n.startsWith(name + ".") || !validSuffix(n.substring(name.length())) || !Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) continue;
                out.add(new Aside(n.substring(name.length()), p, databases(p)));
            }
        }
        out.sort(Comparator.comparing((Aside a) -> a.suffix().substring(a.suffix().lastIndexOf('-'))).reversed());
        return out;
    }

    /**
     * The MySQL set aside under a name, back in its place with its databases, users, settings and certificates; the one
     * of now set aside in its turn. Null when done, otherwise why not, and that everything is as it was (or, when MySQL
     * did not stop either, where its files are).
     */
    public static synchronized String putBack(String suffix, Consumer<String> say) {
        boolean[] stuck = {false};
        String why = back(suffix, say, stuck);
        return why == null || stuck[0] ? why : why + "\n" + I18n.tr("console.mysqlBack.asBefore");
    }

    private static String back(String suffix, Consumer<String> say, boolean[] stuck) {
        if (!validSuffix(suffix) || !Files.isDirectory(aside(dataDir, suffix), LinkOption.NOFOLLOW_LINKS)) return I18n.tr("console.mysqlBack.unknown");
        String keep = ".before-return-" + stamp(clock);
        List<Path[]> moves;
        List<String> now;
        try {
            now = databases();
            moves = plan(keep, true);
            // Each part of the one of before, where it was
            List<Path> places = new ArrayList<>();
            for (String c : tlsConfs) places.add(Path.of(c));
            for (String c : MysqlSocket.myCnfs) places.add(Path.of(c));
            places.add(sslDir());
            for (Path p : places) {
                Path a = aside(p, suffix);
                if (!there(a)) continue;
                boolean folder = p.equals(sslDir());
                if (folder ? !Files.isDirectory(a, LinkOption.NOFOLLOW_LINKS) : !Files.isRegularFile(a, LinkOption.NOFOLLOW_LINKS))
                    return a + (folder ? " is not a folder" : " is not a regular file");
                moves.add(new Path[] {a, p});
            }
            moves.add(new Path[] {aside(dataDir, suffix), dataDir});
        } catch (IOException e) {
            return e.getMessage();
        }
        boolean ran;
        try {
            ran = running();
        } catch (IOException e) {
            return e.getMessage();
        }
        if (ran) {
            say.accept(I18n.tr("console.mysql.stopping"));
            String not = stopped(say);
            if (not != null) {
                stuck[0] = true;
                return I18n.tr("console.mysql.notStopped", Map.of("error", not));
            }
        }
        String boot = startsWithServer();
        startWithServer("NO");
        try {
            now = databases();
            move(moves);
        } catch (IOException e) {
            asFound(boot, ran, say);
            return e.toString();
        }
        startWithServer("YES");
        String why = started(say);
        if (why != null) {
            say.accept(I18n.tr("console.mysqlBack.undoing"));
            // Its files are not moved while it uses them.
            String not = mayRun() ? stopped(say) : null;
            if (not != null) {
                stuck[0] = true;
                return why + "\n" + I18n.tr("console.mysqlBack.stuck", Map.of("error", not, "path", aside(dataDir, keep).toString()));
            }
            startWithServer("NO");
            reversed(moves);
            asFound(boot, ran, say);
            return why;
        }
        for (String l : said(moves)) {
            LOGGER.info("[MysqlReinstall] DONE: " + l);
            say.accept("  | " + l);
        }
        // The one of now had no database: nothing to keep.
        if (now.isEmpty() && there(aside(dataDir, keep)))
            runner.run(Duration.ofMinutes(30), "/bin/rm", "-rf", aside(dataDir, keep).toString());
        else if (!now.isEmpty())
            say.accept(I18n.trn("console.mysqlBack.kept", now.size(), Map.of("path", aside(dataDir, keep).toString(), "command", command(keep))));
        if (!users.ask(keep, suffix)) say.accept(I18n.tr("console.mysql.usersNot"));
        return null;
    }

    /** MySQL started with what was put back, and signed in to: null, or why not. */
    private static String started(Consumer<String> say) {
        try {
            // Its my.cnf may be of before the panel's folder of settings: the line put there, as at every start.
            MysqlSocket.confDirMade(say::accept);
        } catch (IOException e) {
            return e.toString();
        }
        say.accept(I18n.tr("console.mysqlBack.starting"));
        String why = startedAndAnswers(say);
        if (why == null || !why.contains(DENIED)) return why;
        // Its root has the password of then, changed in the panel since: given the panel's again, as at the installation.
        say.accept(I18n.tr("console.mysqlBack.password"));
        String not = stopped(say);
        if (not != null) return I18n.tr("console.mysql.notStopped", Map.of("error", not));
        Path[] made = new Path[2];
        try {
            rootPasswordFile(made);
            return startedAndAnswers(say);
        } catch (IOException e) {
            return e.toString();
        } finally {
            rootPasswordFileGone(made);
        }
    }

    /** MySQL's answer to a password that is not its user's (ER_ACCESS_DENIED_ERROR). */
    static final String DENIED = "MySQL error 1045";
    /** Where the file with root's password is made for the start that reads it, and MySQL's group. */
    static Path tmp = Path.of("/var/tmp");
    static String mysqlGroup = "mysql";
    private static final Pattern FOLDERS = Pattern.compile("mysql-back\\.[0-9]{1,20}");

    /**
     * What MySQL reads at one start to give root the panel's password (init_file): a file in a folder of a random name,
     * root's, that only MySQL's group may open and nobody but root may change, and the setting that names it in the
     * panel's folder of settings. Both removed at once after
     * (rootPasswordFileGone). The first of the two is the folder, the second the setting.
     */
    private static void rootPasswordFile(Path[] made) throws IOException {
        Path conf = MysqlSocket.confDir();
        if (conf == null) throw new IOException("no folder for MySQL's settings");
        String password = org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword();
        AtomicReplace.removeLeftoverFolders(tmp, FOLDERS, java.time.Instant.now());
        made[0] = Files.createTempDirectory(tmp, "mysql-back.", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Path sql = made[0].resolve("root.sql");
        Files.createFile(sql, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.writeString(sql, "ALTER USER 'root'@'localhost' IDENTIFIED WITH caching_sha2_password BY '"
                + password.replace("\\", "\\\\").replace("'", "''") + "';\n");
        var mysql = sql.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByGroupName(mysqlGroup);
        for (Path p : new Path[] {sql, made[0]}) {
            Files.getFileAttributeView(p, java.nio.file.attribute.PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).setGroup(mysql);
            Files.setPosixFilePermissions(p, PosixFilePermissions.fromString(p.equals(sql) ? "rw-r-----" : "rwx--x---"));
        }
        made[1] = conf.resolve(ONCE);
        Files.deleteIfExists(made[1]);
        Files.writeString(made[1], "# Written by DaemoxCP Web for one start of MySQL, then removed (" + FLAG + ").\n[mysqld]\ninit_file = " + sql + "\n",
                StandardOpenOption.CREATE_NEW);
    }

    private static final String ONCE = "panel-root-password-once.cnf";

    /** How long the server has been up; null when it is not known. A variable only for the tests. */
    static java.util.function.Supplier<Duration> upFor = ServerStart::up;

    /**
     * At the panel's start: that setting and its file, left by a power cut in the middle of a way back. MySQL would read
     * them at every start, and give root the password of that day again after the panel has changed it.
     */
    public static void leftoversAtBoot() {
        // A folder made and not named by a setting yet when the power went: one of before this start of the server at once,
        // any other when it is old enough not to be of a way back going on in a terminal now.
        AtomicReplace.removeLeftoverFolders(tmp, FOLDERS, java.time.Instant.now());
        java.time.Duration up = upFor.get();
        if (up != null) AtomicReplace.removeLeftoverFolders(tmp, FOLDERS, java.time.Instant.now().minus(up).plus(AtomicReplace.LEFTOVER_AGE));
        Path conf = MysqlSocket.confDir();
        Path once = conf == null ? null : conf.resolve(ONCE);
        if (once == null || !Files.isRegularFile(once, LinkOption.NOFOLLOW_LINKS)) return;
        Path folder = null;
        try {
            Matcher m = Pattern.compile("(?m)^init_file = (\\S+)/root\\.sql$").matcher(Files.readString(once));
            if (m.find()) {
                Path f = Path.of(m.group(1));
                if (tmp.equals(f.getParent()) && f.getFileName().toString().startsWith("mysql-back.") && Files.isDirectory(f, LinkOption.NOFOLLOW_LINKS)) folder = f;
            }
        } catch (IOException | java.nio.file.InvalidPathException e) {
            LOGGER.warning("[MysqlReinstall] " + once + " not read: " + e.getMessage());
        }
        rootPasswordFileGone(new Path[] {folder, once});
        LOGGER.info("[MysqlReinstall] DONE: " + once + ", left by a way back that was interrupted, removed");
    }

    private static void rootPasswordFileGone(Path[] made) {
        for (Path p : new Path[] {made[1], made[0] == null ? null : made[0].resolve("root.sql"), made[0]}) {
            if (p == null) continue;
            try {
                Files.deleteIfExists(p);
            } catch (IOException e) {
                LOGGER.warning("[MysqlReinstall] " + p + " not removed: " + e.getMessage());
            }
        }
    }

    private static String startedAndAnswers(Consumer<String> say) {
        Shell.Result r = service("onestart", say);
        if (!r.success()) return I18n.tr("console.mysqlBack.notStarted", Map.of("error", error(r)));
        long until = System.nanoTime() + wait.toNanos();
        String why;
        int gone = 0;
        do {
            why = signIn.why();
            if (why == null) return null;
            // A password that is not its own does not become right by waiting.
            if (why.contains(DENIED)) break;
            // One that ended at once (its log says why) is not waited for; one that is recovering runs.
            gone = mayRun() ? 0 : gone + 1;
            if (gone == 10 || !paused(1000)) break;
        } while (System.nanoTime() < until);
        return I18n.tr("console.mysqlBack.noAnswer", Map.of("error", why));
    }

    private static String rootSignsIn() {
        try (Connection c = org.daemoxcp.web.db.MysqlLocal.root(org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword(), "mysql")) {
            return null;
        } catch (SQLException | RuntimeException e) {
            return org.daemoxcp.web.db.MysqlLocal.said(e);
        }
    }
}
