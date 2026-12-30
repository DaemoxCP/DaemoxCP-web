package org.daemoxcp.web.system;

import org.daemoxcp.web.Main;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.security.AuthStore;
import org.daemoxcp.web.db.DatabaseManager;
import org.daemoxcp.web.webserver.Access;
import org.daemoxcp.web.webserver.Routes;
import org.daemoxcp.web.webserver.WebSessions;
import org.json.JSONObject;

import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * The scheduled restart: until it happens the panel changes nothing (RestartLock), and it is not scheduled over a job
 * still running (RunningWork), as in DaemoxCP Mail.
 *
 *  1. which requests count as a change, on the real routes: the POSTs that only read stay possible (the actions
 *     declared with reading(), the ".view" ones), and the two holes found on 2026-11-28 are closed (proxy_check, and
 *     os_patch_preview, whose place the search for updates took);
 *  2. what stays possible during the lock (cancelling, restarting now, confirming who you are), the time read from
 *     ps, the earliest of two restarts, the file the panel writes;
 *  3. the route check, end to end: 409 with X-Panel-Restart and the handler never runs, before the confirmation,
 *     in the audit log; reads, the cancel and the confirmation pass; "unknown" refuses too; no restart, no lock; the
 *     update of the panel's Java refuses the same way, with its own reason;
 *  4. the jobs running: the turns, a registry's job, one stuck for six hours, a registry that cannot be read;
 *  2b. pgrep's answers: one it cannot read is asked again after a pause, each said in the log with its exit code and
 *     first line (made printable, bounded); two in a row give "unknown"; an interrupt gives "unknown" and keeps it;
 *  5. on FreeBSD, the real reading: a process named shutdown, seen by pgrep, its time from the panel's file;
 *  6. in the sources: a watcher registered by a static initializer is there before what it watches gets anything. A
 *     class is initialized when first used: the watcher watches its own class's field, or one of another class that
 *     only its own file fills (the Let's Encrypt certbots, watched by MysqlTlsActions and filled by the class split
 *     out of it, were not, CLASS-SPLIT.md stage 4e).
 *
 * Run it from an empty directory that holds "database/" (the SQLite path is relative):
 *   (D=$(mktemp -d) && mkdir $D/database && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.system.RestartLockTest)
 */
public class RestartLockTest {

    private static int failures = 0;
    static final PrintStream OUT = System.out;

    static void check(String what, boolean ok) {
        OUT.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failures++;
    }

    static Access route(String path) {
        return Routes.all().stream().filter(r -> r.path().equals(path)).findFirst().orElseThrow().access();
    }

    static boolean changes(String path, String action) {
        return route(path).changes("POST", action);
    }

    public static void main(String[] args) throws Exception {
        org.daemoxcp.web.security.TestHooks.secretsIn(Paths.get("config"));
        PrintStream real = System.out;
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        Main.dbManager = new DatabaseManager();
        if (Main.dbManager.check_tables() < 2) { Main.dbManager.create_tables(); Main.dbManager.insert_data_default(); }
        Main.dbManager.ensureAuthTablesExist();
        AuthStore.migrate();
        Main.sessionsManager = new WebSessions();
        FakeExchange.useTemporaryAuthLog();
        System.setOut(real);
        I18n.setCurrent("en");

        which();
        pure();
        answers();
        guard();
        runningWork();
        realReading();
        watchersInSources();
        OUT.println(failures == 0 ? "\nAll checks passed." : "\nFailed checks: " + failures);
        if (failures > 0) System.exit(1);
    }

    static void which() {
        OUT.println("== Which requests count as a change ==");
        check("a GET never does, nor a page", !route("/php_config_api").changes("GET", null)
                && Routes.all().stream().filter(r -> r.access().kind() == Access.Kind.PAGE).noneMatch(r -> r.access().changes("POST", null)));
        check("saving php.ini, a site, a database, a cron job, a service: they do", changes("/php_config_api", "save_ini")
                && changes("/insert_vhost", null) && changes("/insert_mysql_user_db", null) && changes("/cron_api", "save")
                && changes("/services_action", null) && changes("/files_api", "save"));
        check("an action not in a table counts as a change", changes("/system_api", "no_such_action") && changes("/kafka_api", "no_such_action"));
        check("PHP: checking a text and following an extension's installation do not (the page polls it every 1.5 s)",
                !changes("/php_config_api", "validate") && !changes("/php_config_api", "validate_security")
                && !changes("/php_config_api", "install_extension_status"));
        check("MySQL: validate_mycnf does not; 'validate' is not one of its actions, so it counts",
                !changes("/mysql_config_api", "validate_mycnf") && changes("/mysql_config_api", "validate"));
        check("Cloudflare: testing the token does not, saving it does", !changes("/cloudflare_api", "test") && changes("/cloudflare_api", "save"));
        check("Kafka: the migration's check and the presets' export only read", !changes("/kafka_api", "migration_verify")
                && !changes("/kafka_api", "export_presets") && !changes("/kafka_api", "status"));
        check("Kafka: starting the stream, a deletion, the removal do", changes("/kafka_api", "stream_start")
                && changes("/kafka_api", "delete_connector") && changes("/kafka_api", "kafka_uninstall"));
        check("system: the reads do not (packages_status, rc_status, reboot_preview)", !changes("/system_api", "packages_status")
                && !changes("/system_api", "rc_status") && !changes("/system_api", "reboot_preview"));
        check("system: the search for updates starts a root job that downloads: a change, with system.manage (where the patches'"
                + " preview was until UPDATES-LIKE-MAIL.md stage 5c)", changes("/system_api", "updates_search")
                && "system.manage".equals(route("/system_api").actionPermission("updates_search")));
        check("settings: proxy_check may reload pf: a change, with its confirmation", changes("/system_api", "proxy_check")
                && route("/system_api").needsConfirmation("POST", "proxy_check"));
        check("settings: the states only read (proxy_status, report_status, addresses_status)", !changes("/system_api", "proxy_status")
                && !changes("/system_api", "report_status") && !changes("/system_api", "addresses_status"));
        check("the restart's own actions count as changes (the lock lets them through by name)",
                changes("/system_api", "reboot_now") && changes("/system_api", "reboot_cancel"));
    }

    static void pure() throws Exception {
        OUT.println("\n== What stays possible, the time, the file ==");
        check("cancelling, restarting now, confirming who you are", RestartLock.exempt("/system_api", "reboot_cancel")
                && RestartLock.exempt("/system_api", "reboot_now") && RestartLock.exempt("/api/stepup", "code_verify")
                && RestartLock.exempt("/api/stepup", null));
        check("nothing else: another action, another route, no action", !RestartLock.exempt("/system_api", "update_everything")
                && !RestartLock.exempt("/system_api", "reboot_preview_x") && !RestartLock.exempt("/kafka_api", "reboot_cancel")
                && !RestartLock.exempt("/system_api", null) && !RestartLock.exempt(null, "reboot_cancel"));

        long now = 1_800_000_000_000L;
        check("the panel's command: started 300 s ago, +5 minutes -> now",
                RestartLock.atFromPs("300 /sbin/shutdown -r +5 Restart requested by DaemoxCP Web", now) == now);
        check("+15, started 60 s ago", RestartLock.atFromPs("60 shutdown -r +15 msg", now) == now - 60_000 + 15 * 60_000);
        check("now: when it started", RestartLock.atFromPs("2 shutdown -r now", now) == now - 2_000);
        check("an absolute time (2330) or no time: unknown", RestartLock.atFromPs("10 shutdown -r 2330", now) == 0
                && RestartLock.atFromPs("10 shutdown -r", now) == 0);
        check("a line of another shape: unknown", RestartLock.atFromPs("", now) == 0 && RestartLock.atFromPs("x shutdown -r +5", now) == 0
                && RestartLock.atFromPs("10", now) == 0);
        check("two restarts: the earlier one", RestartLock.earliest(RestartLock.earliest(Long.MAX_VALUE, now + 60_000), now + 5_000) == now + 5_000);
        check("one with no known time: unknown, it could be the first", RestartLock.earliest(now + 5_000, 0) == 0
                && RestartLock.earliest(0, now + 5_000) == 0);

        Path dir = Files.createTempDirectory("restart-lock");
        PackageQueue.turnLock = Files.createTempDirectory("restart-lock-turn").resolve("package-turn.lock");
        Path before = RestartLock.AT;
        try {
            RestartLock.AT = dir.resolve("db").resolve("reboot-at");
            RestartLock.record("4321", now);
            check("recorded: pid and time, its folder made", Files.readString(RestartLock.AT).trim().equals("4321 " + now));
            RestartLock.record("not-a-pid", now);
            check("a pid of another shape is not written", Files.readString(RestartLock.AT).trim().equals("4321 " + now));
            RestartLock.cleared();
            check("cancelled: the file is gone", !Files.exists(RestartLock.AT));
            RestartLock.cleared();
            check("cancelling twice is not an error", !Files.exists(RestartLock.AT));
        } finally {
            RestartLock.AT = before;
            Files.deleteIfExists(dir.resolve("db").resolve("reboot-at"));
            Files.deleteIfExists(dir.resolve("db"));
            Files.deleteIfExists(dir);
        }
        check("the state's two constants: none is known, unknown is not", RestartLock.State.NONE.known() && !RestartLock.State.NONE.scheduled()
                && !RestartLock.State.UNKNOWN.known());
    }

    /** pgrep's answers, given in its place: what read() makes of them, how many times it asks, what it logs. */
    static void answers() throws Exception {
        OUT.println("\n== pgrep's answers ==");
        java.util.function.Supplier<org.daemoxcp.web.util.Shell.Result> realPgrep = RestartLock.pgrep;
        long realPause = RestartLock.againAfterMs;
        java.util.logging.Logger logger = java.util.logging.Logger.getLogger(RestartLock.class.getName());
        List<java.util.logging.LogRecord> logged = new java.util.concurrent.CopyOnWriteArrayList<>();
        java.util.logging.Handler catcher = new java.util.logging.Handler() {
            @Override public void publish(java.util.logging.LogRecord r) { logged.add(r); }
            @Override public void flush() { }
            @Override public void close() { }
        };
        logger.addHandler(catcher);
        try {
            RestartLock.againAfterMs = 200;
            var none = result(1, "");
            var cannot = result(3, "pgrep: Cannot get process list");
            List<Long> asked = new ArrayList<>();

            check("a clean first answer: none, asked once, nothing logged",
                    read(asked, logged, none).equals(RestartLock.State.NONE) && asked.size() == 1 && logged.isEmpty());

            RestartLock.State s = read(asked, logged, cannot, none);
            check("one it cannot read, then a clean one: none, asked twice, after the pause (" + gap(asked) + " ms)",
                    s.equals(RestartLock.State.NONE) && asked.size() == 2 && gap(asked) >= 180);
            check("  said once in the log as a warning, with the exit code and the line (" + said(logged) + ")",
                    logged.size() == 1 && logged.get(0).getLevel() == java.util.logging.Level.WARNING
                            && logged.get(0).getMessage().contains("exit 3, \"pgrep: Cannot get process list\"")
                            && logged.get(0).getMessage().contains("asked again"));

            s = read(asked, logged, cannot, cannot);
            check("two in a row: unknown, asked twice, both in the log, the second saying so (" + said(logged) + ")",
                    s.equals(RestartLock.State.UNKNOWN) && asked.size() == 2 && logged.size() == 2
                            && logged.get(1).getLevel() == java.util.logging.Level.WARNING
                            && logged.get(1).getMessage().contains("unknown") && logged.get(1).getMessage().contains("exit 3"));

            check("  exit 1 with a line on it is not 'none': asked again, then unknown",
                    read(asked, logged, result(1, "pgrep: warning"), result(1, "pgrep: warning")).equals(RestartLock.State.UNKNOWN)
                            && asked.size() == 2);
            check("  exit 0 with no number, or with words: asked again, then unknown",
                    read(asked, logged, result(0, ""), result(0, "12 shutdown")).equals(RestartLock.State.UNKNOWN) && asked.size() == 2);
            var late = new org.daemoxcp.web.util.Shell.Result(-1, "", true, List.of());
            s = read(asked, logged, late, late);
            check("  timed out twice: unknown, the log says so (" + said(logged) + ")",
                    s.equals(RestartLock.State.UNKNOWN) && logged.size() == 2 && logged.get(0).getMessage().contains("timed out"));
            check("  a clean answer after one timed out: none", read(asked, logged, late, none).equals(RestartLock.State.NONE));

            Thread.currentThread().interrupt();
            s = read(asked, logged, cannot, none);
            boolean stillInterrupted = Thread.interrupted();
            check("interrupted during the pause: unknown, not asked again, the interrupt kept",
                    s.equals(RestartLock.State.UNKNOWN) && asked.size() == 1 && stillInterrupted);

            check("what is answered: 0 with numbers, 1 with nothing",
                    RestartLock.answered(result(0, "12")) && RestartLock.answered(result(0, " 12\n3456 \n")) && RestartLock.answered(none)
                            && !RestartLock.answered(result(0, "12\nx")) && !RestartLock.answered(result(0, "12345678"))
                            && !RestartLock.answered(result(2, "")) && !RestartLock.answered(cannot)
                            && !RestartLock.answered(new org.daemoxcp.web.util.Shell.Result(1, "", true, List.of())));
            String noisy = RestartLock.said(result(2, "a\u0007b\u00e8" + "x".repeat(300) + "\nsecond line"));
            check("the log's line: printable, its first line only, 160 characters and '...' at most (" + noisy.length() + ")",
                    noisy.equals("exit 2, \"a?b?" + "x".repeat(156) + "...\"") && !noisy.contains("second"));
            check("  with nothing on it: the exit code alone", RestartLock.said(result(2, "")).equals("exit 2"));
            check("  two short lines: only the first (" + RestartLock.said(result(3, "pgrep: first\nsecond")) + ")",
                    RestartLock.said(result(3, "pgrep: first\nsecond")).equals("exit 3, \"pgrep: first\""));
        } finally {
            RestartLock.pgrep = realPgrep;
            RestartLock.againAfterMs = realPause;
            logger.removeHandler(catcher);
        }
    }

    static org.daemoxcp.web.util.Shell.Result result(int exit, String out) {
        return new org.daemoxcp.web.util.Shell.Result(exit, out, false, List.of());
    }

    /** read() with pgrep answering these in turn; the times it was asked go in asked, its log lines in logged. */
    static RestartLock.State read(List<Long> asked, List<java.util.logging.LogRecord> logged, org.daemoxcp.web.util.Shell.Result... said) {
        asked.clear();
        logged.clear();
        java.util.concurrent.atomic.AtomicInteger next = new java.util.concurrent.atomic.AtomicInteger();
        RestartLock.pgrep = () -> {
            asked.add(System.nanoTime() / 1_000_000);
            int i = next.getAndIncrement();
            return i < said.length ? said[i] : result(3, "asked more times than answers");
        };
        return RestartLock.read(System.currentTimeMillis());
    }

    static long gap(List<Long> asked) {
        return asked.size() < 2 ? -1 : asked.get(1) - asked.get(0);
    }

    static String said(List<java.util.logging.LogRecord> logged) {
        return logged.stream().map(java.util.logging.LogRecord::getMessage).toList().toString();
    }

    /** The handler behind the check: it records that it ran. */
    static final List<String> REACHED = new ArrayList<>();
    static final com.sun.net.httpserver.HttpHandler STUB = ex -> {
        REACHED.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        byte[] ok = "{\"success\":true}".getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(200, ok.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(ok); }
    };

    static FakeExchange through(String path, String method, JSONObject body) throws Exception {
        REACHED.clear();
        return FakeExchange.run(Access.guard(route(path), STUB),
                new FakeExchange(method, path, body == null ? null : body.toString()).withCookie());
    }

    static void lock(RestartLock.State s) {
        RestartLock.reader = now -> s;
        RestartLock.forget();
    }

    static int refusals() throws Exception {
        try (Statement st = Main.dbManager.get_connection().createStatement();
             ResultSet r = st.executeQuery("SELECT COUNT(*) FROM audit_log WHERE action = 'RESTART_LOCK_REFUSED'")) {
            return r.next() ? r.getInt(1) : -1;
        }
    }

    static String lastDetail() throws Exception {
        try (Statement st = Main.dbManager.get_connection().createStatement();
             ResultSet r = st.executeQuery("SELECT detail FROM audit_log WHERE action = 'RESTART_LOCK_REFUSED' ORDER BY id DESC LIMIT 1")) {
            return r.next() ? r.getString(1) : "";
        }
    }

    static void guard() throws Exception {
        OUT.println("\n== The route check, end to end ==");
        AuthStore.Admin admin = AuthStore.adminByUsername("Admin").orElseThrow();
        Object[] s = Main.sessionsManager.Add_Session(FakeExchange.UA, FakeExchange.IP);
        Main.sessionsManager.setUsername((String) s[1], admin.username());
        FakeExchange.cookie = s[0] + "=" + s[1];
        String sid = (String) s[1];
        JSONObject save = new JSONObject().put("action", "save_ini").put("content", "memory_limit = 128M");
        try {
            long at = System.currentTimeMillis() + 10 * 60_000;
            lock(new RestartLock.State(true, at, true));
            int before = refusals();
            FakeExchange no = through("/php_config_api", "POST", save);
            check("a change during the lock: 409 with X-Panel-Restart: scheduled", no.status == 409
                    && "scheduled".equals(no.responseHeaders.getFirst(Access.RESTART_HEADER)));
            check("... the handler never ran", REACHED.isEmpty());
            check("... the page is told why and when", no.json().optBoolean("restart_scheduled") && no.json().optLong("restart_at") == at
                    && no.json().optString("error").equals(I18n.tr("server.restartLock.refused"))
                    && no.json().optString("message").equals(no.json().optString("error")));
            check("... before the confirmation: no passkey asked for a request refused anyway",
                    no.responseHeaders.getFirst(Access.CONFIRMATION_HEADER) == null);
            check("... and it is in the audit log", refusals() == before + 1);
            through("/php_config_api", "POST", new JSONObject().put("action", "save_ini\nFORGED line"));
            check("an action of another shape is not written in the log", lastDetail().equals("route=/php_config_api action=?"));
            check("a site, a database: refused too", through("/insert_vhost", "POST", new JSONObject()).status == 409
                    && through("/insert_mysql_user_db", "POST", new JSONObject()).status == 409 && REACHED.isEmpty());
            check("the stream's start (POST) is refused", through("/kafka_api", "POST", new JSONObject().put("action", "stream_start")).status == 409);
            check("a read passes: GET, a declared read, a .view action", through("/php_config_api", "GET", null).status == 200
                    && through("/php_config_api", "POST", new JSONObject().put("action", "install_extension_status")).status == 200
                    && through("/system_api", "POST", new JSONObject().put("action", "reboot_preview")).status == 200);
            FakeExchange cancel = through("/system_api", "POST", new JSONObject().put("action", "reboot_cancel"));
            check("cancelling is not locked: it asks who you are first (system.manage)", cancel.status == 403
                    && "needed".equals(cancel.responseHeaders.getFirst(Access.CONFIRMATION_HEADER)));
            Main.sessionsManager.markReauthenticated(sid);
            check("... and once confirmed it reaches the handler", through("/system_api", "POST", new JSONObject().put("action", "reboot_cancel")).status == 200
                    && REACHED.size() == 1);
            check("restarting now too", through("/system_api", "POST", new JSONObject().put("action", "reboot_now")).status == 200);
            check("confirmed, a change is still refused: the lock is not the confirmation",
                    through("/php_config_api", "POST", save).status == 409 && REACHED.isEmpty());

            lock(RestartLock.State.UNKNOWN);
            FakeExchange unknown = through("/php_config_api", "POST", save);
            check("the state cannot be read: refused, X-Panel-Restart: unknown, with its own message", unknown.status == 409
                    && "unknown".equals(unknown.responseHeaders.getFirst(Access.RESTART_HEADER))
                    && unknown.json().optString("error").equals(I18n.tr("server.restartLock.unknown")) && REACHED.isEmpty());

            lock(new RestartLock.State(true, 0, true));
            FakeExchange noTime = through("/php_config_api", "POST", save);
            check("a restart with no known time: refused, no time given", noTime.status == 409 && !noTime.json().has("restart_at"));

            lock(RestartLock.State.NONE);
            check("no restart: the change passes", through("/php_config_api", "POST", save).status == 200 && REACHED.size() == 1);

            // The panel's Java being updated (JavaUpdate): the panel is about to stop, or has just started again.
            Path realDir = JavaUpdate.dir;
            JavaUpdate.dir = Files.createTempDirectory("restart-lock-java");
            try {
                String now = java.time.Instant.now().toString();
                Files.writeString(JavaUpdate.statusFile(), "state=running\nstep=keep\npid=\nupdated=" + now + "\n");
                FakeExchange busy = through("/php_config_api", "POST", save);
                check("the panel's Java being updated: a change is refused (409) with its reason, not as a restart", busy.status == 409 && busy.json().optBoolean("java_running")
                        && busy.json().optString("error").equals(I18n.tr("server.turn.javaRunning")) && busy.responseHeaders.getFirst(Access.RESTART_HEADER) == null && REACHED.isEmpty());
                check("... a read passes, the page follows it", through("/system_api", "POST", new JSONObject().put("action", "package_turn")).status == 200);
                check("... restarting the server is not locked", through("/system_api", "POST", new JSONObject().put("action", "reboot_now")).status == 200);
                Files.writeString(JavaUpdate.statusFile(), "state=done\nstep=end\npid=1\nupdated=" + now + "\n");
                check("... once it has ended the change passes", through("/php_config_api", "POST", save).status == 200 && REACHED.size() == 1);
            } finally {
                Files.deleteIfExists(JavaUpdate.statusFile());
                Files.deleteIfExists(JavaUpdate.dir);
                JavaUpdate.dir = realDir;
            }
        } finally {
            lock(RestartLock.State.NONE);
            RestartLock.reader = RestartLock::read;
            RestartLock.forget();
        }
    }

    static final Map<String, String[]> JOBS = new ConcurrentHashMap<>();
    /** A registry of section 4 that cannot be read, until its check is done. */
    static volatile boolean unreadable = true;

    static void runningWork() {
        OUT.println("\n== The jobs running ==");
        // A registry of this test, as the areas register theirs: { status, started }.
        RunningWork.watch(() -> {
            long now = System.currentTimeMillis();
            for (Map.Entry<String, String[]> e : JOBS.entrySet())
                if (RunningWork.running(e.getValue()[0], Long.parseLong(e.getValue()[1]), now))
                    return RunningWork.described("A test job", e.getKey());
            return null;
        });
        check("idle: nothing running", RunningWork.first() == null);
        long now = System.currentTimeMillis();
        JOBS.put("t-1", new String[]{"running", String.valueOf(now - 60_000)});
        check("a registry's job running: named, with its id", "A test job (t-1)".equals(RunningWork.first()));
        JOBS.put("t-1", new String[]{"pending", String.valueOf(now)});
        check("pending counts: its thread is about to start", "A test job (t-1)".equals(RunningWork.first()));
        JOBS.put("t-1", new String[]{"completed", String.valueOf(now)});
        check("finished: no longer", RunningWork.first() == null);
        JOBS.put("t-1", new String[]{"running", String.valueOf(now - RunningWork.STUCK_MS - 1000)});
        check("running for more than six hours: a defect, it does not keep the restart away", RunningWork.first() == null);
        JOBS.clear();

        String turn = "restart-lock-test-" + System.nanoTime();
        check("the packages' turn taken", PackageQueue.take(turn, "Test maintenance") == null);
        try {
            String w = RunningWork.first();
            check("... is a job running, named", w != null && w.startsWith("Test maintenance"));
        } finally {
            PackageQueue.release(turn);
        }
        check("the Kafka turn taken", KafkaOperation.take(turn, "Test reset") == null);
        try {
            String w = RunningWork.first();
            check("... is a job running, named", w != null && w.startsWith("Test reset"));
        } finally {
            KafkaOperation.release(turn);
        }
        check("both released: idle again", RunningWork.first() == null);

        // The jobs of the System, PHP, MySQL TLS and Kafka pages (KafkaJob), as their registries hand them over.
        org.daemoxcp.web.handlers.kafka.KafkaJob job = new org.daemoxcp.web.handlers.kafka.KafkaJob("os-patch-7", "os_patch", "Security patches");
        List<org.daemoxcp.web.handlers.kafka.KafkaJob> list = List.of(job);
        check("a KafkaJob pending, then running: described with its id",
                "Security patches (os-patch-7)".equals(org.daemoxcp.web.handlers.kafka.KafkaJob.firstRunning(list))
                && (job.status = "running") != null
                && "Security patches (os-patch-7)".equals(org.daemoxcp.web.handlers.kafka.KafkaJob.firstRunning(list)));
        job.status = "error";
        check("... ended with an error: no longer", org.daemoxcp.web.handlers.kafka.KafkaJob.firstRunning(list) == null);
        job.status = "running";
        job.startTime = System.currentTimeMillis() - RunningWork.STUCK_MS - 1;
        check("... stuck for six hours: no longer", org.daemoxcp.web.handlers.kafka.KafkaJob.firstRunning(list) == null);

        // The registries of the Kafka and SQL jobs: their watches are in the handlers that start the jobs, built when the
        // server starts (Class.forName runs their static blocks as building them does).
        try {
            for (String h : List.of("org.daemoxcp.web.handlers.kafka.KafkaApi", "org.daemoxcp.web.handlers.sql.SqlImportStart",
                    "org.daemoxcp.web.handlers.sql.SqlExportStart")) Class.forName(h);
        } catch (ClassNotFoundException e) {
            check("the handlers are there", false);
        }
        org.daemoxcp.web.handlers.kafka.KafkaJob kj = new org.daemoxcp.web.handlers.kafka.KafkaJob("del-1", "delete_connector", "Deleting a connector");
        org.daemoxcp.web.handlers.kafka.KafkaJobRegistry.kafkaJobs.put(kj.id, kj);
        check("a Kafka job in its registry: running work", "Deleting a connector (del-1)".equals(RunningWork.first()));
        org.daemoxcp.web.handlers.kafka.KafkaJobRegistry.kafkaJobs.remove(kj.id);
        org.daemoxcp.web.handlers.sql.SqlImportJob ij = new org.daemoxcp.web.handlers.sql.SqlImportJob("imp-1");
        ij.database = "shop";
        org.daemoxcp.web.handlers.sql.SqlJobs.importJobs.put(ij.id, ij);
        String w = RunningWork.first();
        check("an SQL import in its registry: running work, with its database", w != null && w.contains("shop") && w.endsWith("(imp-1)"));
        org.daemoxcp.web.handlers.sql.SqlJobs.importJobs.remove(ij.id);
        org.daemoxcp.web.handlers.sql.SqlExportJob ej = new org.daemoxcp.web.handlers.sql.SqlExportJob("exp-1");
        ej.database = "blog";
        ej.status = "running";
        org.daemoxcp.web.handlers.sql.SqlJobs.exportJobs.put(ej.id, ej);
        w = RunningWork.first();
        check("an SQL export in its registry: running work, with its database", w != null && w.contains("blog") && w.endsWith("(exp-1)"));
        ej.status = "completed";
        check("... ended: no longer", RunningWork.first() == null);
        org.daemoxcp.web.handlers.sql.SqlJobs.exportJobs.remove(ej.id);

        RunningWork.watch(() -> { if (unreadable) throw new IllegalStateException("unreadable"); return null; });
        check("a registry that cannot be read: not idle ('I don't know' is not 'nothing')", "?".equals(RunningWork.first()));
        unreadable = false;   // readable again, for what follows
        check("the descriptions", RunningWork.described("Patches", "os-patch-1").equals("Patches (os-patch-1)")
                && RunningWork.described("", "x").equals("(x)") && RunningWork.described(null, "x").equals("(x)"));
    }

    /** On FreeBSD: a process named shutdown (a copy of sleep), seen by the real reading. Elsewhere it is skipped. */
    static void realReading() throws Exception {
        OUT.println("\n== The real reading (pgrep, ps) ==");
        if (!System.getProperty("os.name", "").toLowerCase().contains("freebsd")) {
            OUT.println("  SKIPPED not FreeBSD: run it on the VM");
            return;
        }
        Path dir = Files.createTempDirectory("restart-lock-real");
        Path fake = dir.resolve("shutdown");
        Files.copy(Path.of("/bin/sleep"), fake);
        fake.toFile().setExecutable(true);
        Path before = RestartLock.AT;
        RestartLock.AT = dir.resolve("reboot-at");
        long now = System.currentTimeMillis();
        check("with no shutdown process: none, known", RestartLock.read(now).equals(RestartLock.State.NONE));
        Process p = new ProcessBuilder(fake.toString(), "120").redirectErrorStream(true).start();
        Process q = null;
        try {
            Thread.sleep(500);
            String pid = String.valueOf(p.pid());
            RestartLock.State s = RestartLock.read(System.currentTimeMillis());
            check("a process named shutdown: scheduled, known; its time unknown ('120' is not '+N')",
                    s.scheduled() && s.known() && s.at() == 0);
            long at = System.currentTimeMillis() + 7 * 60_000;
            RestartLock.record(pid, at);
            s = RestartLock.read(System.currentTimeMillis());
            check("the panel's file for this process gives the time", s.scheduled() && s.at() == at);
            Files.writeString(RestartLock.AT, "1 " + at + "\n");
            check("a file for another process does not", RestartLock.read(System.currentTimeMillis()).at() == 0);
            q = new ProcessBuilder(fake.toString(), "120").redirectErrorStream(true).start();
            Thread.sleep(500);
            // The time recorded for the one pgrep lists first: a reading that stops at the first would find it.
            String first = org.daemoxcp.web.util.Shell.run("/bin/pgrep", "-x", "shutdown").output().trim().split("\\s+")[0];
            RestartLock.record(first, at);
            s = RestartLock.read(System.currentTimeMillis());
            check("a second one with no known time, listed after: still scheduled, the time unknown", s.scheduled() && s.at() == 0);
        } finally {
            p.destroy();
            if (q != null) q.destroy();
            p.waitFor(5, TimeUnit.SECONDS);
            if (q != null) q.waitFor(5, TimeUnit.SECONDS);
            RestartLock.AT = before;
            Files.deleteIfExists(dir.resolve("reboot-at"));
            Files.deleteIfExists(fake);
            Files.deleteIfExists(dir);
        }
        check("the processes gone: no restart", !RestartLock.read(System.currentTimeMillis()).scheduled());
        notRoots();
    }

    /**
     * Security review 01/12/2026, F6: a process named shutdown that is not the host's root's is no restart. Another user's
     * (a site's PHP, with a copy of sleep), and root's inside a jail (a PHP jail's root): before, either locked every
     * administrator out of every change.
     */
    static void notRoots() throws Exception {
        OUT.println("\n== Not the host's root's shutdown (F6) ==");
        Path dir = Files.createTempDirectory("restart-lock-users");
        Files.setPosixFilePermissions(dir, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
        Path fake = dir.resolve("shutdown");
        Files.copy(Path.of("/bin/sleep"), fake);
        Files.setPosixFilePermissions(fake, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
        Process user = new ProcessBuilder("/usr/bin/su", "-m", "nobody", "-c", "exec " + fake + " 120").redirectErrorStream(true).start();
        Path inJail = null;
        String jid = null;
        Process jailed = null;
        try {
            Thread.sleep(700);
            String seen = org.daemoxcp.web.util.Shell.run("/bin/pgrep", "-x", "shutdown").output().trim();
            check("nobody's shutdown runs, and a bare pgrep -x sees it: " + seen, !seen.isEmpty());
            RestartLock.State s = RestartLock.read(System.currentTimeMillis());
            check("  it is no restart: none, known", s.equals(RestartLock.State.NONE));
            String jls = org.daemoxcp.web.util.Shell.run("/usr/sbin/jls", "-h", "jid", "path").output().trim();
            String[] lines = jls.split("\n");
            if (lines.length >= 2 && lines[1].trim().matches("[0-9]+ /\\S+")) {
                String[] f = lines[1].trim().split(" ");
                jid = f[0];
                // A folder of its own in the jail's /tmp, and in it a copy of sleep named shutdown, started as the jail's root.
                inJail = Path.of(f[1], "tmp", "restart-lock-" + ProcessHandle.current().pid(), "shutdown");
                Files.createDirectory(inJail.getParent());
                Files.copy(Path.of("/bin/sleep"), inJail);
                Files.setPosixFilePermissions(inJail, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
                jailed = new ProcessBuilder("/usr/sbin/jexec", jid, "/tmp/" + inJail.getParent().getFileName() + "/shutdown", "120")
                        .redirectErrorStream(true).start();
                Thread.sleep(700);
                String rootSeen = org.daemoxcp.web.util.Shell.run("/bin/pgrep", "-j", jid, "-U", "0", "-x", "shutdown").output().trim();
                check("root's shutdown in jail " + jid + " runs as root: " + rootSeen, !rootSeen.isEmpty());
                check("  it is no restart either", RestartLock.read(System.currentTimeMillis()).equals(RestartLock.State.NONE));
            } else {
                check("a running jail to try it in (jls: " + jls + ")", false);
            }
        } finally {
            user.destroy();
            user.waitFor(5, TimeUnit.SECONDS);
            org.daemoxcp.web.util.Shell.run("/bin/kill", String.valueOf(user.pid()));
            for (String pid : org.daemoxcp.web.util.Shell.run("/bin/pgrep", "-U", "nobody", "-x", "shutdown").output().trim().split("\\s+"))
                if (pid.matches("[0-9]+")) org.daemoxcp.web.util.Shell.run("/bin/kill", pid);
            if (jailed != null) {
                jailed.destroy();
                jailed.waitFor(5, TimeUnit.SECONDS);
                for (String pid : org.daemoxcp.web.util.Shell.run("/bin/pgrep", "-j", jid, "-x", "shutdown").output().trim().split("\\s+"))
                    if (pid.matches("[0-9]+")) org.daemoxcp.web.util.Shell.run("/bin/kill", pid);
            }
            if (inJail != null) {
                Files.deleteIfExists(inJail);
                Files.deleteIfExists(inJail.getParent());
            }
            Files.deleteIfExists(fake);
            Files.deleteIfExists(dir);
        }
        Thread.sleep(300);
        check("all gone: a bare pgrep -x finds none", org.daemoxcp.web.util.Shell.run("/bin/pgrep", "-x", "shutdown").exitCode() == 1);
    }

    /** 6. A watcher registered by a static initializer is there before what it watches gets anything. */
    static void watchersInSources() throws Exception {
        OUT.println("\n== 6. The watchers, in the sources ==");
        Path src = Path.of("src/main/java");
        if (!Files.isDirectory(src)) { check("the sources are here (run from the folder with src/)", false); return; }
        Map<Path, String> files = new java.util.TreeMap<>();
        try (var walk = Files.walk(src)) {
            for (Path f : walk.filter(x -> x.toString().endsWith(".java")).toList()) files.put(f, Files.readString(f));
        }
        java.util.regex.Pattern watched = java.util.regex.Pattern.compile("\\b([A-Z][A-Za-z0-9]*)\\.([a-z][A-Za-z0-9]*)\\.(values|keySet|entrySet|isEmpty|size)\\(");
        List<String> wrong = new ArrayList<>();
        int blocks = 0;
        for (Map.Entry<Path, String> f : files.entrySet()) {
            String text = f.getValue(), cls = f.getKey().getFileName().toString().replace(".java", "");
            for (int at = text.indexOf("static {"); at >= 0; at = text.indexOf("static {", at + 1)) {
                int open = text.indexOf('{', at), depth = 0, end = open;
                for (; end < text.length(); end++) {
                    if (text.charAt(end) == '{') depth++;
                    else if (text.charAt(end) == '}' && --depth == 0) break;
                }
                String block = text.substring(at, Math.min(end + 1, text.length()));
                if (!block.contains("RunningWork.watch(")) continue;
                blocks++;
                java.util.regex.Matcher m = watched.matcher(block);
                while (m.find()) {
                    if (m.group(1).equals(cls)) continue;
                    // another class's field: only this file may fill it, or it can get something before the watcher exists
                    java.util.regex.Pattern fill = java.util.regex.Pattern.compile("\\b(" + m.group(1) + "\\.)?" + m.group(2) + "\\.(put|putIfAbsent|compute|computeIfAbsent|merge)\\(");
                    for (Map.Entry<Path, String> o : files.entrySet()) {
                        if (o.getKey().equals(f.getKey())) continue;
                        java.util.regex.Matcher q = fill.matcher(o.getValue());
                        while (q.find())
                            if (q.group(1) != null || o.getKey().getFileName().toString().equals(m.group(1) + ".java"))
                                wrong.add(cls + " watches " + m.group(1) + "." + m.group(2) + ", which " + o.getKey().getFileName() + " fills");
                    }
                }
            }
        }
        check(blocks + " static initializers register a watcher, each there before what it watches gets anything"
                + (wrong.isEmpty() ? "" : ": " + wrong), blocks >= 8 && wrong.isEmpty());
        String acme = files.getOrDefault(src.resolve("org/daemoxcp/web/system/SiteAcme.java"), "");
        check("  a site's Let's Encrypt order watched by SiteAcme, with its own field",
                acme.contains("static { RunningWork.watch(() -> running == null ? null : RunningWork.described(\"Let's Encrypt\", running)); }"));
        // Every reading of shutdown processes through RestartLock's, the host's root's only (security review 01/12/2026,
        // F6): a bare "pgrep ... shutdown" anywhere counts any user's and any jail's.
        List<String> bare = new ArrayList<>();
        java.util.regex.Pattern anyPgrep = java.util.regex.Pattern.compile("pgrep[^\n\"]*shutdown");
        for (Map.Entry<Path, String> f : files.entrySet()) {
            java.util.regex.Matcher m = anyPgrep.matcher(f.getValue());
            while (m.find())
                if (!f.getKey().endsWith(Path.of("org/daemoxcp/web/system/RestartLock.java")))
                    bare.add(f.getKey().getFileName() + ": " + m.group());
        }
        String lock = files.getOrDefault(src.resolve("org/daemoxcp/web/system/RestartLock.java"), "");
        String reboot = files.getOrDefault(src.resolve("org/daemoxcp/web/system/ServerReboot.java"), "");
        check("shutdown processes read only as the host's root's, through RestartLock" + (bare.isEmpty() ? "" : ": " + bare),
                bare.isEmpty() && lock.contains("PGREP = \"pgrep -U 0 -j none -x shutdown\"")
                        && lock.contains("PGREP_NEWEST = \"pgrep -n -U 0 -j none -x shutdown\"")
                        && reboot.split("RestartLock\\.PGREP", -1).length - 1 >= 5);
        // Every reading of the processes in the code says whose they are, root's or the server's own: by its name alone, a
        // program of any user or jail is taken for the system's (29/12/2026).
        List<String> byName = new ArrayList<>();
        java.util.regex.Pattern reading = java.util.regex.Pattern.compile("pgrep(?:\", \"| )-[^\n]{0,60}"), says = java.util.regex.Pattern.compile("U(?:\", \"| )0|j(?:\", \"| )none|-F");
        try (java.util.stream.Stream<Path> all = Files.walk(Path.of("src/main/java"))) {
            for (Path f : all.filter(x -> x.toString().endsWith(".java")).toList())
                for (String l : Files.readString(f).split("\n")) {
                    java.util.regex.Matcher m = reading.matcher(l);
                    if (!l.strip().startsWith("*") && !l.strip().startsWith("//") && !l.strip().startsWith("/*") && m.find() && !says.matcher(m.group()).find()) byName.add(f.getFileName() + ": " + m.group());
                }
        }
        check("no process is looked for by its name alone" + (byName.isEmpty() ? "" : ": " + byName), byName.isEmpty());
        String registry = files.getOrDefault(src.resolve("org/daemoxcp/web/handlers/kafka/KafkaJobRegistry.java"), "");
        check("  the Kafka jobs watched by KafkaJobRegistry, with its map", registry.contains("RunningWork.watch(() -> KafkaJob.firstRunning(kafkaJobs.values()))"));

        // And running: only the class that holds and fills the order initialized (nothing else of the sites used in this
        // test), an order of a site's certificate makes the restart wait. (Until 19/12/2026 this was MySQL's certbot
        // waiting for its DNS record, gone with MySQL's Let's Encrypt choice: MYSQL-ACCOUNT-CERTS.md 3.3b.)
        Class<?> acmeClass = Class.forName("org.daemoxcp.web.system.SiteAcme");
        java.lang.reflect.Field field = acmeClass.getDeclaredField("running");
        field.setAccessible(true);
        check("  idle before", RunningWork.first() == null);
        try {
            field.set(null, "shop.example.net");
            String why = RunningWork.first();
            check("  a site's certificate being got, put in SiteAcme's own field: the restart waits (" + why + ")",
                    RunningWork.described("Let's Encrypt", "shop.example.net").equals(why));
        } finally {
            field.set(null, null);
        }
        check("  gone: nothing waits for it", RunningWork.first() == null);
    }
}
