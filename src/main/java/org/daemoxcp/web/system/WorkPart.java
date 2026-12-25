package org.daemoxcp.web.system;

import org.daemoxcp.web.util.Shell;
import org.daemoxcp.web.webserver.WorkChannel;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.logging.Logger;

/**
 * The work part (29/11/2026, ROOT-REDUCTION.md, approved by the owner on 29/11): a process of the panel's that runs the
 * work routes' handlers as its own user, {@code daemoxcp_work}, with the secrets those handlers need and nothing else,
 * so that a defect in their code gives that user, not root. Started and stopped by the root part, as the web part is
 * (PanelSeparation): {@code chroot -u -g -G}, {@code env -C}, {@code daemon -r}.
 *
 * <p>Its files: {@code work/} (0700 daemoxcp_work: its database, its temporary files), which root never writes nor
 * opens; {@code work-config/} (0750 root:daemoxcp_work: its secrets file, written by root); the socket's folder
 * {@code /var/run/daemoxcp-web-work/} (0700 daemoxcp_work); its log beside the web part's; the panel update's hand-off
 * folder {@code /var/db/daemoxcp-web/update-files} (0700 daemoxcp_work: the release it downloads, ReleaseDownload).
 *
 * <p>When it cannot start, the work routes say so and why, and nothing falls back to root (decision 3 (a) of
 * ROOT-REDUCTION.md): the root routes keep working.
 */
public final class WorkPart {

    private static final Logger LOGGER = Logger.getLogger(WorkPart.class.getName());

    public static final String USER = "daemoxcp_work";
    public static final String GROUP = USER;
    static final String GECOS = Product.NAME + " work part";
    static final PanelUser WORK_USER = new PanelUser(USER, GECOS);

    /**
     * The routes the work part serves; the root part forwards them after its checks. Stage 1: the Cloudflare page.
     * Stage 2: the database pages (list, create, open or local, delete, change the password, description, primary keys,
     * empty, the SQL page's list of databases). SITES-OUT-OF-ROOT.md stage 6c: a site's settings (caching, response
     * headers, PHP error profile, its file drawn again), which root reads and draws for them (SiteOps); the Sites list,
     * the "New site" form's parent certificate, the Cloudflare switch of a deletion, a site's key, its files' permissions,
     * which root reads, saves or does for them and writes the line of.
     */
    public static final Set<String> ROUTES = Set.of("/cloudflare_api",
            "/get_mysql_user_db_list", "/insert_mysql_user_db", "/mysql_user_remote", "/mysql_user_site", "/delete_mysql_user", "/change_mysql_user",
            "/update_mysql_description", "/primary_keys_api", "/api/truncate_database", "/api/sql/databases",
            // Stage 5: the SQL import and export pages, with their folders.
            "/api/sql/files", "/api/sql/import/start", "/api/sql/import/status", "/api/sql/import/cancel",
            "/api/sql/import/prerequisites", "/api/sql/export/start", "/api/sql/export/status", "/api/sql/export/files",
            "/api/sql/export/download", "/api/sql/export/delete",
            // SITES-OUT-OF-ROOT.md stage 6c: a site's settings.
            "/api/vhost_caching", "/api/vhost_https", "/vhost_php_api", "/api/vhost_regenerate",
            "/get_vhosts", "/vhost_parent_certs", "/vhost_cf_sync", "/api/vhost_key", "/api/fix_permissions",
            "/api/nginx_health", "/api/fix_all_ssl_permissions", "/api/vhost_checker", "/api/ssl_diagnostics", "/api/vhost_users", "/files_api",
            "/api/vhost_certificate", "/insert_vhost", "/modify_virtualhost", "/delete_vhost", "/api/ftp");

    static Path panelDir = Path.of("").toAbsolutePath();
    static Path runDir = Path.of(System.getProperty("daemoxcp.web.work.run.dir", "/var/run/" + Product.SLUG + "-work"));
    static Path log = Path.of(RcService.DATA_DIR, "panel-work.log");
    /** What the terminal menu shows (Chooser): one line, written by the root part at every change. */
    static Path stateFile = Path.of(RcService.DATA_DIR, "work-part.state");
    static final String TITLE = Product.SLUG + "-work";
    /** How long the work part has to answer once started. */
    public static final long ANSWER_SECONDS = 90;

    private static volatile boolean active;
    /** True from the moment the root part decides to start it until the start has answered or failed. */
    private static volatile boolean starting;
    private static volatile String notAvailable = "not started yet";
    /** Over once the root part's first start of the work part has answered or failed (awaitFirstStart). */
    private static final java.util.concurrent.CountDownLatch FIRST_START = new java.util.concurrent.CountDownLatch(1);
    private static boolean hookAdded;
    /** The root part is shutting down: no work part is launched any more (stopAtShutdown). */
    private static volatile boolean shuttingDown;
    private static boolean runningWorkWatched;

    private WorkPart() {}

    /** The work part's own folder: its database and temporary files. Root never writes in it nor opens what is in it. */
    public static Path folder() { return panelDir.resolve("work"); }

    /** Its database, relative to the panel's folder (the work part starts there). */
    public static final String DATABASE_URL = "jdbc:sqlite:work/work.db";

    /**
     * The Kafka page's actions the work part serves (stage 4): the root part forwards /kafka_api by its action. Those
     * that need only Kafka Connect's API, the Kafka command line, MySQL and the panel's database, each within its
     * request (4a), and the connectors' deletion, alone or with the failed ones (4b: the file of a connector's MySQL
     * password, root's, through the root operation kafka_connector_secret_remove), a connector's snapshot phase and the
     * orphan topics (4b: Kafka's tools without a shell). The services, the settings, the migrations, the uninstall, the
     * full reset, the snapshots' disk and logs (snapshot_progress) and MySQL's TLS stay root's.
     */
    public static final Set<String> KAFKA_ACTIONS = Set.of(
            "list_connectors_with_status", "connector_status", "pause_connector", "resume_connector",
            "restart_connector", "copy_connector_again", "update_connector_description", "get_mysql_users", "get_mysql_host",
            "save_preset", "list_presets", "delete_preset", "export_presets", "import_presets",
            "list_topics", "create_topic", "delete_topic",
            "delete_connector", "cleanup_failed_connectors", "snapshot_phase", "orphan_topics", "orphan_topics_delete");

    /**
     * The MySQL page's actions the work part serves (stage 3): what needs only MySQL's root password and files every
     * user reads (my.cnf): MySQL's information, variables, status, processes and security check, the Kafka parameters'
     * check, the quick parameters, my.cnf's text and its check, a process ended. Root keeps what writes my.cnf, restarts
     * MySQL, opens pf to other machines, reads or empties the slow log as mysql, and lists my.cnf's copies: their folder
     * is root's only (0700, the copies 0600). Until 06/12/2026 the list was here, the work part was refused the folder,
     * and the page showed no copy at all.
     */
    public static final Set<String> MYSQL_CONFIG_ACTIONS = Set.of(
            "info", "kafka_check", "get_params", "get_mycnf", "variables", "status", "processlist", "security_check",
            "kill_processes", "validate_mycnf");

    /** The routes the work part serves for some of their actions only: the root part forwards those, by the action. */
    public static final java.util.Map<String, Set<String>> SPLIT_ROUTES = java.util.Map.of("/kafka_api", KAFKA_ACTIONS,
            "/mysql_config_api", MYSQL_CONFIG_ACTIONS);

    /**
     * The action of a GET, from its query (?action=...): the MySQL page reads with GET. Null without one, or with one
     * of another shape (the page's actions are lowercase words with underscores). Pure.
     */
    public static String queryAction(String rawQuery) {
        if (rawQuery == null) return null;
        String found = null;
        for (String part : rawQuery.split("&")) {
            if (!part.startsWith("action=")) continue;
            if (found != null) return null;   // two actions: neither
            found = part.substring("action=".length());
        }
        return found != null && found.matches("[a-z_]{1,40}") ? found : null;
    }

    /**
     * The actions of a split route that ask about a job: they go where the job runs. The work part's jobs (a connector
     * deleted with its topics, the failed ones cleaned) have ids that start with {@link #JOB_PREFIX}; root's never do.
     */
    public static final Set<String> JOB_ACTIONS = Set.of("kafka_job_status");

    /** The start of the ids of the work part's jobs and streams. */
    public static final String JOB_PREFIX = "work-";

    /** True for the id of a job of the work part's. Pure. */
    public static boolean workJob(String jobId) {
        return jobId != null && jobId.startsWith(JOB_PREFIX) && jobId.length() <= 200;
    }

    /** True if the work part serves this action of a split route (the job it asks about, for {@link #JOB_ACTIONS}). Pure. */
    public static boolean servesAction(String route, String action, String jobId) {
        Set<String> actions = SPLIT_ROUTES.get(route);
        if (actions == null || action == null) return false;
        // The jobs are the Kafka page's: a job's question on another route is that route's own action, or none.
        return actions.contains(action) || ("/kafka_api".equals(route) && JOB_ACTIONS.contains(action) && workJob(jobId));
    }

    /**
     * The routes root serves itself and hands a part of to the work part, with a request of its own (stage 4b): the
     * Kafka stream, whose connector creations run in the work part while the full reset stays root's. The work part
     * serves them only as root sends them (a POST with the operation's parameters), never a browser's request.
     */
    public static final Set<String> STREAM_ROUTES = Set.of("/kafka_sse");

    /** The SQL files to import and the dumps (stage 5): the work part's folders, root never writes in them. */
    public static Path sqlImports() { return panelDir.resolve("sql_imports"); }
    public static Path sqlExports() { return panelDir.resolve("sql_exports"); }

    /** The folder of its secrets file: root's, readable by its group. */
    public static Path configFolder() { return panelDir.resolve("work-config"); }

    public static Path socket() { return runDir.resolve("work.sock"); }
    static Path supervisorPid() { return runDir.resolve("work-supervisor.pid"); }
    static Path workPid() { return runDir.resolve("work.pid"); }

    /** True while the work part answers its routes. */
    public static boolean active() { return active; }

    /**
     * True in a root part that runs with a work part (it started one, whatever came of it): what is the work part's
     * is asked of it, and never done by root when the work part does not answer (decision 3 (a)). False in the tests and
     * in the work part itself.
     */
    public static boolean used() { return used && !Shell.inWorkPart(); }
    private static volatile boolean used;

    /**
     * Something the work part fetches from the Internet for root (stage 7: the release check, Cloudflare's lists): its
     * answer, which root checks before using; IOException when the work part does not answer.
     */
    public static JSONObject fetch(String name, long seconds) throws IOException {
        return call(name, new JSONObject(), seconds);
    }

    /** Why the work routes are not available now, or null when they are. */
    public static String notAvailableReason() { return active ? null : notAvailable; }

    /**
     * The root part, at its start: prepares and starts the work part and waits for it to answer, then moves to it what
     * is its (WorkCloudflare). Null if it answers; otherwise the reason, already in the log.
     */
    public static synchronized String start() {
        // If the root part shuts down for any reason, the work part stops with it. Registered before the work part is
        // launched, not once it answers: a TERM while the root part waited for it (a service stop during a start, an
        // update going back) left it running alone, with its daemon(8) ready to start it again (the same defect as the
        // web part's, DaemoxCP Mail 16/12/2026). The hook's stop waits for this start (both hold the class's lock), so
        // it finds the supervisor of a work part launched a moment before.
        if (!hookAdded) {
            hookAdded = true;
            Runtime.getRuntime().addShutdownHook(new Thread(WorkPart::stopAtShutdown, "work-part-stop"));
        }
        used = true;
        starting = true;
        try {
            return startOrReason();
        } finally {
            starting = false;
            FIRST_START.countDown();
        }
    }

    /** The root part, before the thread that starts it: its readers wait for it instead of saying it is not there. */
    public static void markStarting() { if (!active) starting = true; }

    /**
     * Waits while the work part is starting, up to the time given: true if it answers. The root part's readers of a
     * moved table (WorkTables) use it in the first seconds after a start, when the work part is not there yet.
     */
    public static boolean awaitStarted(java.time.Duration most) {
        long until = System.nanoTime() + most.toNanos();
        while (!active && starting && System.nanoTime() < until) {
            try { Thread.sleep(200); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
        }
        return active;
    }

    /**
     * Waits for the root part's first start of the work part to be over, answered or failed, up to the time given: true
     * if it answers. For what a start runs in the background before it starts the work part (bootRepairs): awaitStarted
     * does not wait before markStarting, and such a reader of a moved table found no reader yet and an empty table, or
     * "not started yet", and did nothing without a word (05/12/2026: SiteUserGrants, measured on the VM).
     */
    public static boolean awaitFirstStart(java.time.Duration most) {
        try {
            FIRST_START.await(most.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return active;
    }

    private static String startOrReason() {
        String why = prepareOrReason();
        // The root operations' socket once the work part's group exists (prepareOrReason makes it): opened before it, at
        // the start of the panel until 12/12/2026, it was refused on a clean install's first start (no such group yet), and
        // the work part had no root operation until the panel was restarted. Without it the work part is not available.
        if (why == null) why = WorkOps.open();
        if (why == null) why = launch();
        if (why != null) {
            stopSupervisor();
            active = false;
            notAvailable = why;
            LOGGER.warning("[WorkPart] the work part is not available, its pages say so: " + why);
            writeState("not available: " + why);
            return why;
        }
        // What is the work part's moves to it before its pages open: they never show it half moved.
        moveTables(org.daemoxcp.web.Main.dbManager);
        clearMysqlUsersIfAsked();
        if (!runningWorkWatched) {
            runningWorkWatched = true;
            // A scheduled restart waits for the work part's jobs (a database's deletion) as for root's (RunningWork).
            RunningWork.watch(() -> {
                if (!active) return null;
                try {
                    String w = WorkChannel.internal(socket(), USER, "running_work", null, 5).optString("work", "");
                    return w.isEmpty() ? null : w;
                } catch (IOException e) {
                    return null;
                }
            });
        }
        active = true;
        notAvailable = null;
        writeState("running as " + USER + ", pid " + readPid(workPid()));
        return null;
    }

    private static String prepareOrReason() {
        if (!"root".equals(System.getProperty("user.name"))) return "the panel is not running as root";
        if (!Files.isExecutable(Path.of("/usr/sbin/daemon"))) return "/usr/sbin/daemon is missing";
        if (!Files.isExecutable(Path.of("/usr/sbin/chroot"))) return "/usr/sbin/chroot is missing";
        try {
            stopLeftover();
            PanelUser.Ensured e = WORK_USER.ensure();
            if (e.problem() != null) return e.problem();
            if (e.created()) LOGGER.info("[WorkPart] DONE: user and group " + USER + " created (no password, no shell, home "
                    + PanelUser.HOME + "): the panel's work part runs with it");
            String jar = PanelSeparation.jarPath(), java = PanelSeparation.javaPath();
            if (jar == null || java == null) return "the panel's jar or java cannot be found";
            // Started from the terminal menu the web part prepares nothing, so a jar copied as 0600 is opened here too.
            PanelSeparation.openJar(Path.of(jar));
            if (!asUser("/bin/test", "-r", jar)) return "the user " + USER + " cannot read " + jar;
            if (!asUser("/bin/test", "-x", panelDir.toString())) return "the user " + USER + " cannot enter " + panelDir;
            if (!asUser("/bin/test", "-x", java)) return "the user " + USER + " cannot run " + java;
            return prepareFiles();
        } catch (Exception e) {
            return "preparing the work part failed: " + e.getMessage();
        }
    }

    static boolean asUser(String... cmd) {
        return RunAs.run(Duration.ofSeconds(20), USER, GROUP, cmd).success();
    }

    /** What changed in this start, for the DONE line (and for the tests). */
    static final List<String> changed = new ArrayList<>();

    /**
     * The work part's files as it needs them; null if everything worked, otherwise the reason. Root creates the work
     * part's folders when they are missing and sets the folder itself, never what is inside: the work part owns that.
     */
    static String prepareFiles() throws IOException {
        changed.clear();
        String own = ownFolder(runDir);
        if (own != null) return own;
        boolean fresh = !Files.exists(folder(), LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(folder());
        if (fresh) {
            // A new folder: its temporary folder made now too, given away first, so the JVM finds it at its first start.
            // An existing work/ is never entered by root: the work part makes its tmp/ itself if it is missing.
            Files.createDirectory(folder());
            Path tmp = Files.createDirectory(folder().resolve("tmp"));
            set(tmp, USER, GROUP, "rwx------");
            changed.add(folder() + " created");
        }
        own = ownFolder(folder());
        if (own != null) return own;
        // A work part's user made again (deleted by hand, a way back and a new upgrade) may have another uid: what is in
        // work/ stays the old one's, and the work part could not open its own database. Given back without following a
        // link and never by full path, never to a file with another name somewhere (SafeTree; HardLinks keeps new hard links out).
        int foreign = foreignOwned(folder(), USER);
        if (foreign > 0) {
            SafeTree.Result r = SafeTree.tree(folder(), USER + ":" + GROUP, null);
            if (!r.ok()) return "the work part's files in " + folder() + " belong to another user and could not be given back: " + r.errorText();
            changed.add(folder() + ": " + foreign + " entr" + (foreign == 1 ? "y" : "ies") + " of another owner given back to " + USER);
        }
        // The SQL folders (stage 5): the work part's, 0700. What root put there (a file to import copied in as root, the
        // dumps written before stage 5) is given to it, without following a link (SafeTree).
        for (Path sql : List.of(sqlImports(), sqlExports())) {
            own = ownFolder(sql);
            if (own != null) return own;
            int foreignSql = foreignOwned(sql, USER);
            if (foreignSql > 0) {
                SafeTree.Result r = SafeTree.tree(sql, USER + ":" + GROUP, "go-rwx");
                if (!r.ok()) return "the files in " + sql + " belong to another user and could not be given to the work part: " + r.errorText();
                changed.add(sql + ": " + foreignSql + " entr" + (foreignSql == 1 ? "y" : "ies") + " given to " + USER);
            }
        }
        Path config = configFolder();
        if (Files.isSymbolicLink(config)) return config + " is a symbolic link";
        if (!Files.exists(config, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectory(config);
            changed.add(config + " created");
        }
        if (!Files.isDirectory(config, LinkOption.NOFOLLOW_LINKS)) return config + " is not a folder";
        set(config, "root", GROUP, "rwxr-x---");
        String secrets = org.daemoxcp.web.security.PanelSecrets.writeWorkPartFile(GROUP);
        if (secrets != null) return secrets;
        // Nothing else of root's goes in work-config/: an entry there that is not the work part's file loses the group.
        // Kafka's client file for the work part, as root's is now (or none, without Kafka).
        String kafkaClient = KafkaAuth.panelClientText();
        String mirrored = null;
        try {
            mirrored = Files.isRegularFile(kafkaClientFile(), LinkOption.NOFOLLOW_LINKS) ? Files.readString(kafkaClientFile()) : null;
        } catch (IOException ignored) { }
        if (!java.util.Objects.equals(kafkaClient, mirrored)) {
            mirrorKafkaClient(kafkaClient);
            changed.add(kafkaClientFile() + (kafkaClient == null ? " removed" : " written"));
        }
        String rest = PanelSeparation.ownedByRootOnlyFor(config, Set.of(org.daemoxcp.web.security.PanelSecrets.WORK_FILE,
                clearMysqlUsersMark().getFileName().toString(), kafkaClientFile().getFileName().toString()), GROUP);
        if (rest != null) return rest;
        // daemon(8) opens the log as the work part's user: root prepares it in its own folder, 0600 for its writer.
        String data = dataFolder(log.getParent());
        if (data != null) return data;
        if (Files.isSymbolicLink(log)) return log + " is a symbolic link";
        if (Files.exists(log) && Files.size(log) > PanelSeparation.LOG_LIMIT)
            Files.move(log, log.resolveSibling(log.getFileName() + ".1"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        if (!Files.exists(log)) Files.createFile(log);
        set(log, USER, "wheel", "rw-------");
        prepareHandoff(ReleaseDownload.folder());
        if (!changed.isEmpty())
            LOGGER.info("[WorkPart] DONE: " + changed.size() + " paths set for the work part (" + USER + "): "
                    + String.join(", ", changed.subList(0, Math.min(8, changed.size()))) + (changed.size() > 8 ? ", ..." : ""));
        return null;
    }

    /**
     * How many entries of the folder and of its folders one level down (work/ and work/tmp/) do not belong to the
     * owner. Root only reads the names and owners here, and only by descriptor (security review 01/12/2026, F47): the
     * folder walked from "/" without links, each entry opened by itself without following it (O_PATH | O_NOFOLLOW), a
     * folder listed through that same descriptor, never by its path again. Read by path, the work part could swap one
     * of its folders for a link between the look and the listing and have root list a folder of root's; an entry it
     * removed meanwhile made the whole start fail. An entry gone by the time it is opened is not counted.
     */
    static int foreignOwned(Path dir, String owner) throws IOException {
        int uid = NativeFiles.uid(owner);
        try (NativeFiles.Fd folder = NativeFiles.openTrusted(dir.toRealPath())) {
            return foreignOwned(folder, uid, 1);
        } catch (NativeFiles.Failure f) {
            throw new IOException(dir + ": " + f.getMessage(), f);
        }
    }

    /** For the tests: run between the look at an entry that is a folder and its listing (the moment a swap would act). */
    static Runnable afterLook = () -> { };

    private static int foreignOwned(NativeFiles.Fd folder, int uid, int levels) throws NativeFiles.Failure {
        int n = 0;
        for (byte[] name : folder.names()) {
            try (NativeFiles.Fd entry = folder.entry(name)) {
                if (entry == null) continue;
                NativeFiles.Stat st = entry.stat();
                if (uid < 0 || st.uid() != uid) n++;
                if (levels > 0 && st.folder()) {
                    afterLook.run();
                    try (NativeFiles.Fd inner = entry.openFolder()) {
                        n += foreignOwned(inner, uid, levels - 1);
                    }
                }
            }
        }
        return n;
    }

    /**
     * A folder of the work part's: created by root if missing (in a folder of root's: /var/run or the panel's), then
     * given to the work part, 0700. A link in its place is refused, an existing one is never entered.
     */
    static String ownFolder(Path dir) throws IOException {
        if (Files.isSymbolicLink(dir)) return dir + " is a symbolic link";
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectory(dir);
            changed.add(dir + " created");
        }
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return dir + " is not a folder";
        set(dir, USER, GROUP, "rwx------");
        return null;
    }

    /** Why the update's hand-off folder cannot be used, or null: the Updates page says it (PanelUpdate). */
    private static volatile String handoffProblem;

    /** Why the update's hand-off folder cannot be used now, or null when it is the work part's as it must be. */
    public static String handoffProblem() { return handoffProblem; }

    /**
     * The panel update's hand-off folder (ONE-CLICK-UPDATE.md, decision 1): the work part downloads a release into it
     * (ReleaseDownload), the update program copies it from there as root. Made by root when missing, in root's data
     * folder; one already there must be a folder, not a link, and is given back to the work part, 0700, like its other
     * folders (never entered by root: what is inside is the work part's). A problem here takes away only the update from
     * the Updates page, which says why, never the work part.
     */
    static void prepareHandoff(Path dir) {
        String problem;
        try {
            problem = ownFolder(dir);
        } catch (IOException | RuntimeException e) {
            problem = "it could not be prepared: " + e.getMessage();
        }
        handoffProblem = problem;
        if (problem != null)
            LOGGER.warning("[WorkPart] the panel update's folder " + dir + " is not usable (" + problem
                    + "): the Updates page cannot install a release until it is fixed");
    }

    /**
     * The folder of the work part's log, the panel's data folder: made by the PHP jails' install and by the service's
     * script, missing when the panel is started from the menu before either (a clean clone, option 8 first: 12/12/2026),
     * and the work part was not available ("preparing the work part failed: .../panel-work.log"). Made as the service's
     * script makes it, root's and 0755, so that the work part's user reaches its log; one already there is left as it
     * is. Null when it is there, otherwise why not.
     */
    static String dataFolder(Path data) throws IOException {
        // A link in its place is there (not followed) and is not a folder: refused below, never made through.
        if (!Files.exists(data, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectories(data);
            set(data, "root", "wheel", "rwxr-xr-x");
            changed.add(data + " created");
        }
        return Files.isDirectory(data, LinkOption.NOFOLLOW_LINKS) ? null : data + " is not a folder";
    }

    private static void set(Path p, String owner, String group, String perms) throws IOException {
        int before = PanelSeparation.changed.size();
        PanelSeparation.set(p, owner, group, perms);
        // PanelSeparation.set records in its own list: the change belongs to this one.
        while (PanelSeparation.changed.size() > before) changed.add(PanelSeparation.changed.remove(before));
    }

    /** Starts it and waits for it to answer; null if it answers, otherwise why not. */
    private static String launch() {
        // A shutdown that came first (its flag is set before it waits for this start): nothing is launched.
        if (shuttingDown) return "the root part is shutting down";
        List<String> cmd = command(PanelSeparation.javaPath(), PanelSeparation.jarPath());
        // chroot(8) starts as root: it gets the environment RunAs gives it, never this process's (RunAs).
        // The panel's own part: with the panel's umask (077), not the 022 of the programs it starts (Shell.CHILD_UMASK).
        Shell.Result r = Shell.runPanelPart(Duration.ofSeconds(30), RunAs.environment(), cmd.toArray(new String[0]));
        if (!r.success()) return "daemon(8) could not start the work part: " + r.outputTrim();
        String why = PanelSeparation.waitForWeb(new PanelSeparation.Probe() {
            @Override public int supervisor() { return WorkPart.supervisor(); }
            @Override public boolean answering() { return ping() != null; }
        }, ANSWER_SECONDS, () -> Thread.sleep(1000));
        if (why == null) {
            LOGGER.info("Panel work part started as " + USER + " (pid " + readPid(workPid()) + "): it answers on " + socket());
            return null;
        }
        return why.equals(PanelSeparation.GONE) ? "the work part stopped right away: see " + log
                : why.equals(PanelSeparation.SILENT) ? "the work part did not answer on " + socket() + " within " + ANSWER_SECONDS
                + " seconds: see " + log : why;
    }

    /** The work part's answer to a ping (its user and pid), or null when it does not answer as itself. */
    static JSONObject ping() {
        try {
            JSONObject a = WorkChannel.internal(socket(), USER, "ping", null, 5);
            return USER.equals(a.optString("user")) ? a : null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** An internal call to the work part, or IOException when it is not available or does not answer. */
    public static JSONObject call(String name, JSONObject args, long seconds) throws IOException {
        if (!active) throw new IOException("the work part is not available: " + notAvailable);
        return WorkChannel.internal(socket(), USER, name, args, seconds);
    }

    /**
     * The daemon(8) line, as the web part's (PanelSeparation.command): daemon(8) itself runs as the user, started
     * through chroot(8), and the panel's folder is where it starts. Its temporary files (the SQLite driver unpacks its
     * library there) go in its own folder, never in the shared /tmp.
     */
    static List<String> command(String javaBin, String jar) {
        List<String> cmd = new ArrayList<>(List.of("/usr/sbin/chroot", "-u", USER, "-g", GROUP, "-G", GROUP, "/",
                "/usr/bin/env", "-i", "-C", panelDir.toString(), "HOME=" + PanelUser.HOME, "USER=" + USER,
                "SHELL=" + PanelUser.SHELL, "PATH=" + RunAs.PATH, "LANG=C.UTF-8",
                "/usr/sbin/daemon", "-r", "-R", "5",
                "-P", supervisorPid().toString(), "-p", workPid().toString(), "-o", log.toString(), "-H", "-t", TITLE, javaBin));
        for (String a : java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments()) {
            if (a.startsWith("-Xm") || (a.startsWith("-Ddaemoxcp.web.") && !a.startsWith("-Ddaemoxcp.web.separation")
                    && !a.startsWith("-D" + Outbound.FROM_ROOT_PART + "="))) cmd.add(a);
        }
        cmd.addAll(Outbound.forWebPart());
        cmd.add("-Djava.io.tmpdir=" + folder().resolve("tmp"));
        cmd.addAll(List.of("-jar", jar, "--work-part"));
        return cmd;
    }

    /**
     * A pid file of the work part's folder: one open that never follows a link nor waits, a few bytes at most (PidFiles;
     * security review 01/12/2026, F66: the check came before a separate read, which a swapped FIFO made wait for ever).
     */
    static int readPid(Path f) {
        return PidFiles.read(f);
    }

    /** The supervisor's pid if it is alive and really is the work part's (its title, its user), otherwise -1. */
    static int supervisor() {
        int pid = readPid(supervisorPid());
        if (pid <= 1) return -1;
        String[] l = Shell.run(Duration.ofSeconds(10), "ps", "-o", "user=", "-o", "command=", "-p", String.valueOf(pid))
                .outputTrim().split("\\s+", 2);
        return l.length == 2 ? recognisedSupervisor(pid, l[0], l[1]) : -1;
    }

    /** The pid if user and command are the work part's supervisor's, otherwise -1. Pure. */
    static int recognisedSupervisor(int pid, String user, String command) {
        if (!USER.equals(user)) return -1;
        return command.startsWith("daemon: " + TITLE + "[") ? pid : -1;
    }

    static void stopLeftover() {
        if (supervisor() > 0) {
            LOGGER.info("[WorkPart] a work part of a previous start was still running: stopped");
            stopSupervisor();
        }
        // Its user runs nothing now: the pid files left are stale, and one that is not a file would stop the start.
        if (endUsersProcesses()) PidFiles.removeStale(supervisorPid(), workPid());
    }

    /**
     * Whatever daemoxcp_work still runs on the host once its work part is stopped, ended: that user exists for the work
     * part alone, and a process left behind (one that keeps swapping the pid file, say) is someone's who took it over
     * (security review 01/12/2026, F66).
     */
    private static boolean endUsersProcesses() {
        if (PidFiles.endAll(USER)) return true;
        LOGGER.warning("[WorkPart] LEFT: processes of " + USER + " still running after the stop");
        return false;
    }

    /**
     * The stop at the root part's shutdown: no work part is launched after it, and one starting now is stopped once its
     * start is over (stop waits for the class's lock, which the start holds).
     */
    static void stopAtShutdown() {
        shuttingDown = true;
        stop();
    }

    /** Stops the work part: SIGTERM to its supervisor, which does not start it again (daemon(8)). */
    public static synchronized void stop() {
        active = false;
        notAvailable = "stopped";
        stopSupervisor();
        endUsersProcesses();
        writeState("stopped with the panel");
    }

    /**
     * The moved tables (WorkTables.MOVED), each over the socket; then, for each table no longer here, the root part's
     * readers ask the work part. Also at the root part's start before the work part answers (Main): a table already
     * moved is asked for, and "not available" until then.
     */
    static void moveTables(org.daemoxcp.web.db.DatabaseManager db) {
        for (WorkTables.Table t : WorkTables.MOVED) {
            String moved = WorkTables.moveIfHere(db, t,
                    t == WorkTables.CF_ACCOUNTS ? org.daemoxcp.web.db.DatabaseManager::ensureCloudflareTable
                            : t == WorkTables.MYSQL_USERS ? org.daemoxcp.web.db.DatabaseManager::addMysqlUsersSite : null, args -> {
                        try {
                            return WorkChannel.internal(socket(), USER, "import_rows", args, 60);
                        } catch (IOException e) {
                            return null;
                        }
                    });
            if (moved != null) {
                if (moved.startsWith("DONE")) LOGGER.info("[WorkPart] " + moved);
                else LOGGER.warning("[WorkPart] " + moved);
            }
        }
        useWorkPartTables(db);
    }

    /** The root part's readers of each table that is no longer here: asked to the work part. */
    public static void useWorkPartTables(org.daemoxcp.web.db.DatabaseManager db) {
        if (!WorkTables.here(db.get_connection(), WorkTables.CF_ACCOUNTS.name()))
            org.daemoxcp.web.db.DatabaseManager.cloudflareMoved = true;
        if (!WorkTables.here(db.get_connection(), WorkTables.MYSQL_USERS.name()))
            org.daemoxcp.web.db.DatabaseManager.mysqlUsersFromWorkPart = () -> WorkTables.fromWorkPart(WorkTables.MYSQL_USERS);
        if (!WorkTables.here(db.get_connection(), WorkTables.KAFKA_PRESETS.name())
                && !WorkTables.here(db.get_connection(), WorkTables.KAFKA_CONNECTORS.name()))
            org.daemoxcp.web.db.DatabaseManager.kafkaFromWorkPart = name -> WorkTables.fromWorkPart(
                    name.equals(WorkTables.KAFKA_CONNECTORS.name()) ? WorkTables.KAFKA_CONNECTORS : WorkTables.KAFKA_PRESETS);
    }

    /** Kafka's client file for the work part's commands (KafkaAuth.clientFile): root's copy, in work-config/. */
    public static Path kafkaClientFile() { return configFolder().resolve("kafka-client.properties"); }

    /**
     * The copy of the panel's Kafka client file (its SASL login) for the work part: written by root whenever it writes
     * its own, 0640 root:daemoxcp_work in work-config/ (root's folder); removed when root's is gone (null).
     */
    public static synchronized void mirrorKafkaClient(String content) {
        Path f = kafkaClientFile();
        try {
            if (!Files.isDirectory(configFolder(), LinkOption.NOFOLLOW_LINKS)) return;
            if (content == null) {
                Files.deleteIfExists(f);
                return;
            }
            Path tmp = f.resolveSibling(f.getFileName() + ".tmp");
            Files.deleteIfExists(tmp);
            Files.createFile(tmp, java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                    java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")));
            Files.writeString(tmp, content);
            java.nio.file.attribute.PosixFileAttributeView v = Files.getFileAttributeView(tmp,
                    java.nio.file.attribute.PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
            v.setGroup(tmp.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByGroupName(GROUP));
            v.setPermissions(java.nio.file.attribute.PosixFilePermissions.fromString("rw-r-----"));
            Files.move(tmp, f, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | RuntimeException e) {
            LOGGER.warning("[WorkPart] the work part's Kafka client file not written: " + e.getMessage());
        }
    }

    /**
     * Root's rows of Kafka's tables, written or removed by the work part (stage 4): the root part's connector creation and
     * deletion, until they move too. True if done.
     */
    public static boolean kafkaConnectorRow(String what, JSONObject row) {
        try {
            return call("kafka_connector_" + what, row, 15).optBoolean("done");
        } catch (IOException e) {
            LOGGER.warning("[WorkPart] a Kafka connector's row not " + ("put".equals(what) ? "written" : "removed") + ": " + e.getMessage());
            return false;
        }
    }

    /**
     * What the terminal asks for the panel's list of the MySQL users, once the table is the work part's: a mark in root's
     * folder, with the name under which the list of now is kept and the one that is put back (MysqlReinstall).
     */
    static Path clearMysqlUsersMark() { return configFolder().resolve("clear-mysql-users"); }

    /**
     * The list of the MySQL users follows MySQL (MysqlReinstall): the one of now kept under a name, the one of another
     * name put back, or none (a new MySQL has no user). Done at once by the panel that runs, otherwise at its next
     * start. True when it is done or asked.
     */
    public static boolean askMysqlUsers(String keep, String back) {
        try {
            Path mark = clearMysqlUsersMark();
            if (!Files.isDirectory(configFolder(), LinkOption.NOFOLLOW_LINKS)) return false;
            JSONObject ask = mysqlUsersAsk(readMysqlUsersMark(mark), keep, back);
            Files.deleteIfExists(mark);
            if (ask == null) return true;
            Files.writeString(mark, ask + "\n", java.nio.file.StandardOpenOption.CREATE_NEW);
            Files.setPosixFilePermissions(mark, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
            if (Files.exists(socket(), LinkOption.NOFOLLOW_LINKS) && swapMysqlUsers(mark) == null) return true;
            LOGGER.info("[WorkPart] The panel's list of MySQL users will follow at the panel's next start (it is the work part's)");
            return true;
        } catch (IOException | RuntimeException e) {
            LOGGER.warning("[WorkPart] the panel's list of MySQL users could not be asked to follow: " + e.getMessage());
            return false;
        }
    }

    /**
     * What to ask when something asked before is not done yet: the list is still the first one's, so it keeps the first
     * name and gets the last one's; back to where it started, nothing (null). Pure.
     */
    static JSONObject mysqlUsersAsk(JSONObject pending, String keep, String back) {
        String first = pending == null ? keep : pending.optString("keep", keep);
        if (first.equals(back)) return null;
        JSONObject ask = new JSONObject().put("keep", first);
        if (back != null) ask.put("back", back);
        return ask;
    }

    /** The mark's content; one of 1.0.3 and before, a sentence, keeps the list under the name of its time. Null without it. */
    private static JSONObject readMysqlUsersMark(Path mark) throws IOException {
        if (!Files.isRegularFile(mark, LinkOption.NOFOLLOW_LINKS)) return null;
        try {
            return new JSONObject(Files.readString(mark));
        } catch (org.json.JSONException e) {
            return new JSONObject().put("keep", MysqlReinstall.suffix(java.time.Clock.fixed(
                    Files.getLastModifiedTime(mark, LinkOption.NOFOLLOW_LINKS).toInstant(), java.time.ZoneOffset.UTC)));
        }
    }

    /** The mark done and removed: null, or why not. */
    private static String swapMysqlUsers(Path mark) {
        try {
            JSONObject a = WorkChannel.internal(socket(), USER, "swap_mysql_users", readMysqlUsersMark(mark), 30);
            Files.deleteIfExists(mark);
            LOGGER.info("[WorkPart] DONE: the panel's list of MySQL users follows MySQL, as the terminal asked: "
                    + a.optInt("kept") + " kept, " + a.optInt("back") + " put back");
            return null;
        } catch (IOException | RuntimeException e) {
            return String.valueOf(e.getMessage());
        }
    }

    /** At the start, once the work part answers: what the terminal asked. */
    private static void clearMysqlUsersIfAsked() {
        Path mark = clearMysqlUsersMark();
        if (!Files.exists(mark, LinkOption.NOFOLLOW_LINKS)) return;
        String why = swapMysqlUsers(mark);
        if (why != null) LOGGER.warning("[WorkPart] the terminal asked the panel's list of MySQL users to follow MySQL, not done yet: " + why);
    }

    /** The state line for the terminal menu, in root's folder (atomic, 0644: it says nothing secret). */
    static void writeState(String line) {
        try {
            Path tmp = stateFile.resolveSibling(stateFile.getFileName() + ".tmp");
            Files.deleteIfExists(tmp);
            Files.writeString(tmp, line.replace('\n', ' ') + "\n", java.nio.file.StandardOpenOption.CREATE_NEW);
            Files.setPosixFilePermissions(tmp, java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"));
            Files.move(tmp, stateFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | RuntimeException e) {
            LOGGER.fine("[WorkPart] state for the menu not written: " + e.getMessage());
        }
    }

    /** For the terminal menu: why the work part is not available, from the running panel's line; null otherwise. */
    public static String menuReason() {
        try {
            if (!Files.isRegularFile(stateFile, LinkOption.NOFOLLOW_LINKS)) return null;
            String l = Files.readString(stateFile).trim();
            return l.startsWith("not available: ") ? l.substring("not available: ".length()) : null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static void stopSupervisor() {
        int pid = supervisor();
        if (pid <= 0) return;
        int child = readPid(workPid());
        Shell.run(Duration.ofSeconds(10), "kill", "-TERM", String.valueOf(pid));
        for (int i = 0; i < 30; i++) {
            if (supervisor() != pid && !alive(child)) return;
            try { Thread.sleep(500); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
        }
        if (supervisor() == pid) Shell.run(Duration.ofSeconds(10), "kill", "-KILL", String.valueOf(pid));
        if (alive(child)) Shell.run(Duration.ofSeconds(10), "kill", "-KILL", String.valueOf(child));
        LOGGER.warning("[WorkPart] the work part did not stop within 15 seconds: killed");
    }

    /** True if the pid is alive and is the work part (java ... --work-part of daemoxcp_work). */
    static boolean alive(int pid) {
        if (pid <= 1) return false;
        String l = Shell.run(Duration.ofSeconds(10), "ps", "-o", "user=", "-o", "command=", "-p", String.valueOf(pid)).outputTrim();
        return l.startsWith(USER + " ") && l.contains("--work-part");
    }
}
