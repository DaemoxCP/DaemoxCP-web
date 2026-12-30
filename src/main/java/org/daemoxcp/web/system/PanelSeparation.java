package org.daemoxcp.web.system;

import org.daemoxcp.web.util.Shell;
import org.daemoxcp.web.webserver.RootChannel;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.GroupPrincipal;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipalLookupService;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.logging.Logger;

/**
 * The panel in two processes (27/11/2026, stage 1b of PRIVILEGE-SEPARATION.md; ported from DaemoxCP Mail): the root
 * part, the process rc.d starts with --web, opens no port; the web part (--web-part) runs as the user daemoxcp_web,
 * answers on the panel's port, serves the sign-in and the account itself, and passes the rest to the root part over a
 * unix socket once the session is valid.
 *
 * <p>What the root part does here:
 * <ul>
 *   <li>the user and the group daemoxcp_web: created if missing; if present they must be the ones the panel creates
 *       (comment, home, shell, no password, no other member in the group), otherwise they belong to someone else and
 *       are not used;</li>
 *   <li>the files: {@code database/} and {@code database/auth/} root's only (0700, the files 0600): since stage 6 the
 *       root part signs in and keeps the sign-in's database, and the web part opens no database at all; {@code config/}
 *       0750 root:daemoxcp_web with the web part's secrets file (0640 root:daemoxcp_web, written by PanelSecrets, with
 *       the TLS key only), the root part's file staying 0600 root;</li>
 *   <li>the socket and the start of the web part with daemon(8), itself running as daemoxcp_web (chroot -u -g -G, then
 *       env -C), which restarts it if it dies;</li>
 *   <li>if a condition is missing, or the web part does not answer within {@link #ANSWER_SECONDS}, what was started is
 *       stopped. Since 28/11/2026 the service then does NOT serve the port as root (fail closed, the owner's decision):
 *       it tries again for a minute and stops, saying why (Main). Nothing is undone: root reads the web part's files
 *       anyway.</li>
 * </ul>
 *
 * <p>To turn the separation off by hand: {@code sysrc daemoxcp_web_opts="-Ddaemoxcp.web.separation=off"} and
 * {@code service daemoxcp_web restart}.
 */
public final class PanelSeparation {

    private static final Logger LOGGER = Logger.getLogger(PanelSeparation.class.getName());

    public static final String USER = "daemoxcp_web";
    public static final String GROUP = USER;
    /** The comment with which the panel creates the user: a daemoxcp_web user with another one is not its own. */
    static final String GECOS = Product.NAME + " web part";
    static final String HOME = PanelUser.HOME;
    static final String SHELL = PanelUser.SHELL;

    /** The folder of the socket and of the pids; the tests move it with -Ddaemoxcp.web.run.dir. */
    static Path runDir = Path.of(System.getProperty("daemoxcp.web.run.dir", "/var/run/" + Product.SLUG));
    static final String TITLE = Product.SLUG + "-part";
    static Path webLog = Path.of(RcService.DATA_DIR, "panel-web.log");
    static final long LOG_LIMIT = 10L * 1024 * 1024;
    /** How long to wait for the web part to answer: JVM startup and the sign-in's database. A few seconds on the VM. */
    static final long ANSWER_SECONDS = 90;
    /** The lowest port the web part can open without root. */
    static final int LOWEST_PORT = 1024;

    /** The panel's folders, relative to its working folder: the tests move them. */
    static Path panelDir = Path.of("").toAbsolutePath();

    private static volatile boolean active;
    private static volatile String notSeparated = "not started yet";
    private static volatile RootChannel channel;
    /** The panel's jar and the JVM's java, found once by the preparation and used by the start. */
    private static volatile String preparedJar, preparedJava;
    private static boolean hookAdded;
    /** daemon(8) was run for the web part, and it was not stopped since: a stop at shutdown waits for its pidfile. */
    static volatile boolean launched;
    /** The root part is shutting down: no web part is launched any more. */
    private static boolean shuttingDown;
    /** How long a stop at shutdown waits for the supervisor of a web part just launched to write its pidfile. */
    static final int LAUNCH_PID_SECONDS = 10;

    private PanelSeparation() {}

    public static Path socket() { return runDir.resolve("root.sock"); }

    /** The web part's own run folder, daemoxcp_web's: its supervisor runs as daemoxcp_web and writes its pidfiles here. */
    static Path webRunDir() { return runDir.resolve("web"); }

    static Path supervisorPid() { return webRunDir().resolve("web-supervisor.pid"); }

    static Path webPid() { return webRunDir().resolve("web.pid"); }

    /** True if the web part runs as its own user and the root part has no port. */
    public static boolean active() { return active; }

    /** Why the panel runs entirely as root; null if it is separated. */
    public static String notSeparatedReason() { return active ? null : notSeparated; }

    /** Turned off by hand (daemoxcp_web_opts) or for tests. */
    public static boolean switchedOff() {
        return "off".equalsIgnoreCase(System.getProperty("daemoxcp.web.separation", ""));
    }

    // ===================== The conditions =====================

    /**
     * Prepares the separation: user, files, free port, no web part left from an earlier start. Null if the web part can
     * be started; otherwise the reason, and the panel stays in one process.
     */
    public static String prepare(int port) {
        String why = prepareOrReason(port);
        if (why != null) notSeparated = why;
        return why;
    }

    private static String prepareOrReason(int port) {
        if (!"root".equals(System.getProperty("user.name"))) return "the panel is not running as root";
        if (switchedOff()) return "switched off with -Ddaemoxcp.web.separation=off";
        if (port < LOWEST_PORT) return "the panel's port " + port + " is below " + LOWEST_PORT + ": only root can open it";
        if (!Files.isExecutable(Path.of("/usr/sbin/daemon"))) return "/usr/sbin/daemon is missing";
        if (!Files.isExecutable(Path.of("/usr/sbin/chroot"))) return "/usr/sbin/chroot is missing";
        try {
            stopLeftover();
            if (!portFree(port)) return "port " + port + " is in use";
            String user = ensureUser();
            if (user != null) return user;
            String jar = jarPath(), java = javaPath();
            if (jar == null || java == null) return "the panel's jar or java cannot be found";
            preparedJar = jar;
            preparedJava = java;
            openJar(Path.of(jar));
            if (!asUser("/bin/test", "-r", jar)) return "the user " + USER + " cannot read " + jar;
            if (!asUser("/bin/test", "-x", panelDir.toString())) return "the user " + USER + " cannot enter " + panelDir;
            if (!asUser("/bin/test", "-x", java)) return "the user " + USER + " cannot run " + java;
            String files = prepareFiles();
            if (files != null) return files;
            return null;
        } catch (Exception e) {
            return "preparing the separation failed: " + e.getMessage();
        }
    }

    /**
     * The panel's jar readable by every user. Copied to the server under a closed umask it is 0600, and until 23/12/2026
     * that alone left the whole panel running as root: the other parts could not read it. It holds no secret.
     */
    static void openJar(Path jar) {
        try {
            if (!Files.isRegularFile(jar, LinkOption.NOFOLLOW_LINKS)) return;
            Set<PosixFilePermission> now = Files.getPosixFilePermissions(jar, LinkOption.NOFOLLOW_LINKS);
            Set<PosixFilePermission> open = EnumSet.of(PosixFilePermission.GROUP_READ, PosixFilePermission.OTHERS_READ);
            if (now.containsAll(open)) return;
            open.addAll(now);
            Files.setPosixFilePermissions(jar, open);
            LOGGER.info("[PanelSeparation] DONE: " + jar + " was " + PosixFilePermissions.toString(now) + ", now "
                    + PosixFilePermissions.toString(open) + ": the panel's other parts, which are not root, read it too");
        } catch (IOException | RuntimeException e) {
            // Not readable all the same: the check that follows says it, with the reason.
            LOGGER.log(java.util.logging.Level.FINE, "The jar's permissions were not changed", e);
        }
    }

    /**
     * A command with the web part's user and only its group, without a shell or PAM: chroot(8) with root /. -G is
     * needed: without it the command kept root's supplementary groups, wheel and operator (measured by DaemoxCP Mail on
     * the VM on 2026-11-07).
     */
    static boolean asUser(String... cmd) {
        List<String> c = new ArrayList<>(List.of("/usr/sbin/chroot", "-u", USER, "-g", GROUP, "-G", GROUP, "/"));
        c.addAll(List.of(cmd));
        return Shell.run(Duration.ofSeconds(20), c.toArray(new String[0])).success();
    }

    static boolean portFree(int port) {
        try (ServerSocket s = new ServerSocket()) {
            s.setReuseAddress(true);
            s.bind(new InetSocketAddress(port));
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** The web part's user as the panel creates it: the checks are in PanelUser, the same as DaemoxCP Mail's. */
    static final PanelUser WEB_USER = new PanelUser(USER, GECOS);

    /** The user daemoxcp_web, created if missing. Null if it exists and is the panel's; otherwise the reason. */
    static String ensureUser() {
        PanelUser.Ensured e = WEB_USER.ensure();
        if (e.problem() != null) return e.problem();
        if (e.created()) LOGGER.info("[PanelSeparation] DONE: user and group " + USER + " created (no password, no shell,"
                + " home " + HOME + "): the panel's web part runs with it");
        return null;
    }

    static String jarPath() {
        try {
            Path p = Path.of(org.daemoxcp.web.Main.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            return Files.isRegularFile(p) ? p.toAbsolutePath().toString() : null;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * The running JVM's java: its own java.home first, which the JVM always knows. The process's path as the kernel gives
     * it (ProcessHandle, from FreeBSD's kern.proc.pathname) only after: at a boot on 01/12/2026 it came back empty
     * moments after it had answered, the start of the web part failed, and the panel did not come back after the reboot.
     * The cause, found on 23/12/2026: ntpd sets the clock right at the boot, FreeBSD moves every process's start with it,
     * and the JVM's own handle (ProcessHandle.current), which remembers the one from before, answers nothing any more.
     * A new handle is asked.
     */
    static String javaPath() {
        Path home = javaHome.get() == null ? null : Path.of(javaHome.get(), "bin", "java");
        if (home != null && Files.isRegularFile(home) && Files.isExecutable(home)) return home.toString();
        return processCommand.get().filter(c -> Files.isExecutable(Path.of(c))).orElse(null);
    }

    /** Where javaPath looks; tests replace them. */
    static java.util.function.Supplier<String> javaHome = () -> System.getProperty("java.home");
    static java.util.function.Supplier<java.util.Optional<String>> processCommand = () -> ProcessHandle.of(ProcessHandle.current().pid()).flatMap(h -> h.info().command());

    // ===================== The files =====================

    /** What changed in this start, for the DONE line (and for the tests). */
    static final List<String> changed = new ArrayList<>();

    /** Brings the files to how the separation wants them; null if everything worked, otherwise the reason. */
    static String prepareFiles() throws IOException {
        changed.clear();
        Path run = runDir;
        if (Files.isSymbolicLink(run) || (Files.exists(run, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(run, LinkOption.NOFOLLOW_LINKS)))
            Files.delete(run);
        Files.createDirectories(run);
        set(run, "root", GROUP, "rwxr-x---");
        Path web = webRunDir();
        if (Files.isSymbolicLink(web) || (Files.exists(web, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(web, LinkOption.NOFOLLOW_LINKS)))
            Files.delete(web);
        Files.createDirectories(web);
        set(web, USER, GROUP, "rwxr-x---");

        // database/: root's only. Since stage 6 (27/11/2026) the web part opens no database: the root part signs in, keeps
        // the sessions and writes the administrators. Until stage 5 the web part crossed database/ (0710) to its own
        // database/auth/: an installation that had it is given back to root here, at every start.
        Path database = panelDir.resolve("database");
        if (!Files.isDirectory(database, LinkOption.NOFOLLOW_LINKS)) return database + " is missing";
        set(database, "root", "wheel", "rwx------");
        String own = ownedByRootOnly(database, Set.of("auth"));
        if (own != null) return own;
        // database/auth/: the sign-in's database, root's. Its owner changes too (it was daemoxcp_web), and so do SQLite's
        // -wal and -shm files, which take the database's owner (measured on the VM).
        Path auth = database.resolve("auth");
        org.daemoxcp.web.security.AuthDatabase.connection();
        if (!Files.isDirectory(auth, LinkOption.NOFOLLOW_LINKS)) return auth + " is missing";
        set(auth, "root", "wheel", "rwx------");
        try (DirectoryStream<Path> all = Files.newDirectoryStream(auth)) {
            for (Path f : all) {
                if (Files.isSymbolicLink(f)) return f + " is a symbolic link";
                if (Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) set(f, "root", "wheel", "rw-------");
            }
        }

        // config/: the web part reads its own secrets file, written by PanelSecrets; the root part's stays 0600 root.
        Path config = panelDir.resolve("config");
        if (!Files.isDirectory(config, LinkOption.NOFOLLOW_LINKS)) return config + " is missing";
        set(config, "root", GROUP, "rwxr-x---");
        String secrets = org.daemoxcp.web.security.PanelSecrets.writeWebPartFile(GROUP);
        if (secrets != null) return secrets;
        String rest = ownedByRootOnly(config, Set.of(org.daemoxcp.web.security.PanelSecrets.WEB_FILE));
        if (rest != null) return rest;

        if (!changed.isEmpty())
            LOGGER.info("[PanelSeparation] DONE: " + changed.size() + " paths set for the separation (" + USER + "): "
                    + String.join(", ", changed.subList(0, Math.min(8, changed.size()))) + (changed.size() > 8 ? ", ..." : ""));
        return null;
    }

    /**
     * The folder's other entries lose every group and other permission, and the web part's group: opening the folder
     * to the group opens none of them. Links are not followed.
     */
    static String ownedByRootOnly(Path dir, Set<String> except) throws IOException {
        return ownedByRootOnlyFor(dir, except, GROUP);
    }

    /** The same for a folder opened to another part's group (the work part's work-config/, WorkPart). */
    static String ownedByRootOnlyFor(Path dir, Set<String> except, String partGroup) throws IOException {
        try (DirectoryStream<Path> all = Files.newDirectoryStream(dir)) {
            for (Path f : all) {
                if (except.contains(f.getFileName().toString()) || Files.isSymbolicLink(f)) continue;
                PosixFileAttributes a = Files.readAttributes(f, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                Set<PosixFilePermission> own = EnumSet.noneOf(PosixFilePermission.class);
                for (PosixFilePermission x : a.permissions()) if (x.name().startsWith("OWNER")) own.add(x);
                // On FreeBSD a new file takes the folder's group (open(2)): those that are not the web part's go back
                // to root's group, besides losing the group and other permissions.
                boolean group = a.group().getName().equals(partGroup);
                if (!own.equals(a.permissions()) || group) {
                    Files.setPosixFilePermissions(f, own);
                    if (group) Files.getFileAttributeView(f, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS)
                            .setGroup(f.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByGroupName("wheel"));
                    changed.add(f + " now only root's");
                }
            }
        }
        return null;
    }

    /**
     * A folder of the panel's kept private: 0700, or {@code separatedMode} when the separation gave it to the web part's
     * group (its group is daemoxcp_web). A root process that tightens it at every start or every write (the console's
     * commands, a secrets write, the panel's database opened) must not shut the running web part out of its sign-in
     * database or its secrets file (found by the service test on the VM, 27/11/2026).
     */
    public static void keepPrivate(Path dir, String separatedMode) throws IOException {
        PosixFileAttributes a = Files.readAttributes(dir, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        boolean separated = GROUP.equals(a.group().getName());
        Set<PosixFilePermission> want = PosixFilePermissions.fromString(separated ? separatedMode : "rwx------");
        if (!a.permissions().equals(want)) Files.setPosixFilePermissions(dir, want);
    }

    /**
     * A file of root's just created in a folder the separation gave to the web part's group: back to root's group. On
     * FreeBSD a new file takes its folder's group (open(2)), so the root part's secrets and their lock, written in
     * config/ (root:daemoxcp_web), became root:daemoxcp_web, and every later start set them back (found on the VM,
     * 27/11/2026). Links are not followed; another group is left as it is.
     */
    public static void rootsGroup(Path f) throws IOException {
        PosixFileAttributeView v = Files.getFileAttributeView(f, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (v == null || !GROUP.equals(v.readAttributes().group().getName())) return;
        v.setGroup(f.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByGroupName("wheel"));
    }

    /** Owner, group and permissions, only if different; records what changed. */
    static void set(Path p, String owner, String group, String perms) throws IOException {
        PosixFileAttributes a = Files.readAttributes(p, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        UserPrincipalLookupService lookup = p.getFileSystem().getUserPrincipalLookupService();
        PosixFileAttributeView view = Files.getFileAttributeView(p, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        boolean c = false;
        if (!a.owner().getName().equals(owner)) { view.setOwner(lookup.lookupPrincipalByName(owner)); c = true; }
        if (!a.group().getName().equals(group)) {
            GroupPrincipal g = lookup.lookupPrincipalByGroupName(group);
            view.setGroup(g);
            c = true;
        }
        Set<PosixFilePermission> want = PosixFilePermissions.fromString(perms);
        if (!a.permissions().equals(want)) { view.setPermissions(want); c = true; }
        if (c) changed.add(p + " " + owner + ":" + group + " " + perms);
    }

    // ===================== The web part =====================

    /**
     * Opens the socket, starts the web part and waits for it to answer. Null if it answers; otherwise it stops what it
     * started and says why. The dispatcher is SSLWebServer in ROOT_PART mode, and so is the longest body of each route.
     */
    public static String startWebPart(int port, RootChannel.Dispatcher dispatcher, RootChannel.BodyLimit bodyLimit) {
        // If the root part shuts down for any reason, the web part stops with it: on its own it would answer 503 to every
        // page (measured by DaemoxCP Mail: an error in the root part left the web part orphaned). Registered before the
        // web part is launched, not once it answers: a TERM while the root part waited for it (a service stop during a
        // start, an upgrade going back) left it running alone on the port, and its daemon(8) restarted it (measured by
        // DaemoxCP Mail on its VM on 16/12/2026; the web panel did the same).
        synchronized (PanelSeparation.class) {
            if (!hookAdded) {
                hookAdded = true;
                Runtime.getRuntime().addShutdownHook(new Thread(PanelSeparation::stopAtShutdown, "web-part-stop"));
            }
        }
        String why;
        try {
            why = startOrReason(port, dispatcher, bodyLimit);
        } catch (RuntimeException e) {
            // An error of its own is a reason like the others: the panel goes on in one process, it does not stop
            // (01/12/2026: a NullPointerException here ended the panel at a boot).
            LOGGER.log(java.util.logging.Level.WARNING, "[PanelSeparation] the web part not started", e);
            why = "the web part could not be started: " + e;
        }
        if (why != null) {
            stop();
            notSeparated = why;
        } else {
            active = true;
            notSeparated = null;
        }
        return why;
    }

    /**
     * The stop at the root part's shutdown. No web part is launched after it. One launched a moment ago may not have
     * its supervisor's pidfile yet (daemon(8) writes it a moment after it returns): waited for, up to
     * LAUNCH_PID_SECONDS, then stopped like {@link #stop}.
     */
    static void stopAtShutdown() {
        synchronized (PanelSeparation.class) {
            shuttingDown = true;
        }
        for (int i = 0; launched && supervisor() <= 0 && i < LAUNCH_PID_SECONDS * 4; i++) {
            try {
                Thread.sleep(250);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        stop();
    }

    private static String startOrReason(int port, RootChannel.Dispatcher dispatcher, RootChannel.BodyLimit bodyLimit) {
        try {
            channel = RootChannel.open(socket(), GROUP, USER, dispatcher, bodyLimit);
        } catch (IOException e) {
            return "the root part's socket " + socket() + " could not be opened: " + e.getMessage();
        }
        try {
            if (Files.exists(webLog) && Files.size(webLog) > LOG_LIMIT)
                Files.move(webLog, webLog.resolveSibling(webLog.getFileName() + ".1"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            LOGGER.warning("[PanelSeparation] the web part's log could not be rotated: " + e.getMessage());
        }
        // daemon(8) opens the log as daemoxcp_web, and cannot create it in root's folder: it is prepared here, readable by
        // its writer only, as daemon(8) creates it (0600).
        try {
            if (Files.isSymbolicLink(webLog)) return webLog + " is a symbolic link";
            if (!Files.exists(webLog)) Files.createFile(webLog);
            set(webLog, USER, "wheel", "rw-------");
        } catch (IOException e) {
            return "the web part's log " + webLog + " could not be prepared: " + e.getMessage();
        }
        String java = preparedJava != null ? preparedJava : javaPath(), jar = preparedJar != null ? preparedJar : jarPath();
        if (java == null || jar == null) return "the panel's jar or java cannot be found";
        List<String> cmd = command(java, jar);
        // The panel's own part: with the panel's umask (077), not the 022 of the programs it starts (Shell.CHILD_UMASK).
        Shell.Result r;
        // Under the class's lock, as the shutdown's flag: either the shutdown comes first and nothing is launched, or the
        // launch is marked before the shutdown's stop looks for it.
        synchronized (PanelSeparation.class) {
            if (shuttingDown) return "the root part is shutting down";
            launched = true;
            r = Shell.runPanelPart(Duration.ofSeconds(30), null, cmd.toArray(new String[0]));
        }
        if (!r.success()) return "daemon(8) could not start the web part: " + r.outputTrim();
        String why = waitForWeb(new Probe() {
            @Override public int supervisor() { return PanelSeparation.supervisor(); }
            @Override public boolean answering() { return USER.equals(listener(port)) && answers(port); }
        }, ANSWER_SECONDS, () -> Thread.sleep(1000));
        if (why == null) {
            LOGGER.info("Panel web part started as " + USER + " (pid " + readPid(webPid()) + ") on port " + port
                    + "; the root part answers only on " + socket());
            return null;
        }
        return why.equals(GONE) ? "the web part stopped right away: see " + webLog
                : why.equals(SILENT) ? "the web part did not answer on port " + port + " within " + ANSWER_SECONDS + " seconds: see " + webLog
                : why;
    }

    /** What waiting for the web part needs: the supervisor's pid (or -1) and whether the web part answers on the port. */
    interface Probe {
        int supervisor();
        boolean answering();
    }

    /** A pause between one check and the next (one second; none in the tests). */
    @FunctionalInterface
    interface Pause {
        void pause() throws InterruptedException;
    }

    static final String GONE = "gone", SILENT = "silent";
    /** How many consecutive checks without a supervisor before saying that the web part has stopped. */
    static final int GONE_CHECKS = 3;

    /**
     * Waits for the web part to answer: null if it answers, GONE if the supervisor is missing for GONE_CHECKS consecutive
     * checks, SILENT if it does not answer within seconds. Before each check a pause: daemon(8) returns when the parent
     * exits, and the supervisor writes its pidfile a moment later (measured by DaemoxCP Mail on 2026-11-20). Pure with
     * respect to Probe and Pause.
     */
    static String waitForWeb(Probe probe, long seconds, Pause pause) {
        int gone = 0;
        for (long i = 0; i < seconds; i++) {
            try {
                pause.pause();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return "interrupted";
            }
            if (probe.supervisor() <= 0) {
                if (++gone >= GONE_CHECKS) return GONE;
                continue;
            }
            gone = 0;
            if (probe.answering()) return null;
        }
        return SILENT;
    }

    /**
     * The daemon(8) line. daemon(8) itself runs as daemoxcp_web, started through chroot(8) like {@link #asUser}: with
     * "-u" only its child drops root, and the supervisor would stay root (measured by DaemoxCP Mail on 2026-11-23).
     * env(1) sets HOME, USER and SHELL, still without a shell, and -C goes back to the panel's folder: chroot(8) moves to
     * /, and the web part finds its files from the folder it starts in. From the root part's JVM only the memory and the
     * panel's properties pass (-Xm*, -Ddaemoxcp.web.*), not daemoxcp.web.separation.
     */
    static List<String> command(String javaBin, String jar) {
        List<String> cmd = new ArrayList<>(List.of("/usr/sbin/chroot", "-u", USER, "-g", GROUP, "-G", GROUP, "/",
                "/usr/bin/env", "-C", panelDir.toString(), "HOME=" + HOME, "USER=" + USER, "SHELL=" + SHELL,
                "/usr/sbin/daemon", "-r", "-R", "5",
                "-P", supervisorPid().toString(), "-p", webPid().toString(), "-o", webLog.toString(), "-H", "-t", TITLE, javaBin));
        for (String a : java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments()) {
            if (a.startsWith("-Xm") || (a.startsWith("-Ddaemoxcp.web.") && !a.startsWith("-Ddaemoxcp.web.separation")
                    && !a.startsWith("-D" + Outbound.FROM_ROOT_PART + "="))) cmd.add(a);
        }
        // IPv6 first or not, as this process chose it: the web part runs no command to ask route (Shell, stage 5).
        cmd.addAll(Outbound.forWebPart());
        cmd.addAll(List.of("-jar", jar, "--web-part"));
        return cmd;
    }

    /** The user of the process listening on the port, from sockstat. */
    public static String listener(int port) {
        for (String l : Shell.run(Duration.ofSeconds(15), "sockstat", "-46l", "-p", String.valueOf(port)).outputTrim().split("\n")) {
            String[] f = l.trim().split("\\s+");
            if (f.length >= 6 && !"USER".equals(f[0]) && f[5].endsWith(":" + port)) return f[0];
        }
        return null;
    }

    /**
     * True if a TLS server answers on the port: a handshake that completes, whatever certificate it shows (it is the web
     * part's own, maybe self-signed). In Java, not curl: FreeBSD's base has no curl.
     */
    public static boolean answers(int port) {
        try {
            javax.net.ssl.SSLContext ctx = javax.net.ssl.SSLContext.getInstance("TLS");
            ctx.init(null, new javax.net.ssl.TrustManager[]{new javax.net.ssl.X509TrustManager() {
                public void checkClientTrusted(java.security.cert.X509Certificate[] c, String a) { }
                public void checkServerTrusted(java.security.cert.X509Certificate[] c, String a) { }
                public java.security.cert.X509Certificate[] getAcceptedIssuers() { return new java.security.cert.X509Certificate[0]; }
            }}, null);
            try (java.net.Socket raw = new java.net.Socket()) {
                raw.connect(new InetSocketAddress("127.0.0.1", port), 5000);
                raw.setSoTimeout(5000);
                try (javax.net.ssl.SSLSocket s = (javax.net.ssl.SSLSocket) ctx.getSocketFactory().createSocket(raw, "127.0.0.1", port, false)) {
                    s.startHandshake();
                    return true;
                }
            }
        } catch (Exception e) {
            return false;
        }
    }

    /** A pid file of daemoxcp_web's folder: never followed, never waited on, a few bytes at most (PidFiles). */
    static int readPid(Path f) {
        return PidFiles.read(f);
    }

    /** The pid of the web part's supervisor if it is alive and really is that one, otherwise -1. */
    static int supervisor() {
        return supervisorIn(supervisorPid(), USER);
    }

    /**
     * The pid written in the pidfile if it is a web part's supervisor (daemon's title) running as {@code owner},
     * otherwise -1. The owner matters: the pidfile is in daemoxcp_web's folder, and the root part sends signals to that
     * pid; a pid of another user's process (root's above all) is never taken for the supervisor.
     */
    static int supervisorIn(Path pidFile, String owner) {
        int pid = readPid(pidFile);
        if (pid <= 1) return -1;
        String[] l = Shell.run(Duration.ofSeconds(10), "ps", "-o", "user=", "-o", "command=", "-p", String.valueOf(pid))
                .outputTrim().split("\\s+", 2);
        return l.length == 2 ? recognisedSupervisor(pid, l[0], l[1], owner) : -1;
    }

    /** The pid if user and command are those of a web part's supervisor run by {@code owner}, otherwise -1. Pure. */
    static int recognisedSupervisor(int pid, String user, String command, String owner) {
        if (!owner.equals(user)) return -1;
        return command.startsWith("daemon: " + TITLE + "[") ? pid : -1;
    }

    /** A web part left over from an earlier start (the root part killed without being able to stop it): it is stopped. */
    static void stopLeftover() {
        if (supervisor() > 0) {
            LOGGER.info("[PanelSeparation] a web part of a previous start was still running: stopped");
            stopSupervisor();
        }
        // Its user runs nothing now: the pid files left are stale, and one that is not a file would stop the start.
        if (endUsersProcesses()) PidFiles.removeStale(supervisorPid(), webPid());
    }

    /**
     * Whatever daemoxcp_web still runs on the host once its web part is stopped, ended: that user exists for the web part
     * alone, and a process left behind is someone's who took it over (security review 01/12/2026, F56).
     */
    private static boolean endUsersProcesses() {
        if (PidFiles.endAll(USER)) return true;
        LOGGER.warning("[PanelSeparation] LEFT: processes of " + USER + " still running after the stop");
        return false;
    }

    /** Stops the web part: SIGTERM to the supervisor, which forwards it and does not restart the web part (daemon(8)). */
    public static synchronized void stop() {
        active = false;
        stopSupervisor();
        launched = false;
        endUsersProcesses();
        RootChannel c = channel;
        channel = null;
        if (c != null) c.close();
    }

    private static void stopSupervisor() {
        int pid = supervisor();
        if (pid <= 0) return;
        stopSupervisor(pid, readPid(webPid()));
    }

    /** SIGTERM to a supervisor already recognised, then SIGKILL to it and its child if they are still there. */
    private static void stopSupervisor(int pid, int child) {
        Shell.run(Duration.ofSeconds(10), "kill", "-TERM", String.valueOf(pid));
        for (int i = 0; i < 30; i++) {
            if (!running(pid) && !alive(child)) return;
            try { Thread.sleep(500); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
        }
        if (running(pid)) Shell.run(Duration.ofSeconds(10), "kill", "-KILL", String.valueOf(pid));
        if (alive(child)) Shell.run(Duration.ofSeconds(10), "kill", "-KILL", String.valueOf(child));
        LOGGER.warning("[PanelSeparation] the web part did not stop within 15 seconds: killed");
    }

    /** True while the process with that pid is still a web part's supervisor (by its title). */
    private static boolean running(int pid) {
        String cmd = Shell.run(Duration.ofSeconds(10), "ps", "-o", "command=", "-p", String.valueOf(pid)).outputTrim();
        return cmd.startsWith("daemon: " + TITLE + "[");
    }

    /** True if the pid is alive and is the web part (java ... --web-part of daemoxcp_web). */
    static boolean alive(int pid) {
        if (pid <= 1) return false;
        String l = Shell.run(Duration.ofSeconds(10), "ps", "-o", "user=", "-o", "command=", "-p", String.valueOf(pid)).outputTrim();
        return l.startsWith(USER + " ") && l.contains("--web-part");
    }
}
