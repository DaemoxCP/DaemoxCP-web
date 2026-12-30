package org.daemoxcp.web.system;

import org.daemoxcp.web.Main;
import org.daemoxcp.web.security.AuthStore;
import org.daemoxcp.web.db.DatabaseManager;
import org.daemoxcp.web.webserver.RootChannel;
import org.daemoxcp.web.webserver.SSLWebServer;
import org.daemoxcp.web.webserver.WebSessions;
import org.json.JSONObject;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.daemoxcp.web.handlers.account.Login;

/**
 * The panel in two processes (PanelSeparation, SSLWebServer's modes, WebSessions.mirror, PanelSecrets' web part file;
 * 27/11/2026), in a temporary folder, as root on the VM:
 *
 * <ol>
 *   <li>The web part's user: the panel's or someone else's (PanelUser).</li>
 *   <li>The daemon(8) line and the wait for the web part.</li>
 *   <li>The conditions: switched off, a port below 1024.</li>
 *   <li>The files: database/ crossable and not readable, database/auth/ the web part's, config/ with the web part's
 *       secrets file only for the group, the root part's file 0600 root.</li>
 *   <li>The web part's secrets file: the sign-in's keys, the TLS key and the SMTP password, never the data key or the
 *       MySQL root password; rewritten at every change; the web part reads it and writes nothing.</li>
 *   <li>The root part's copy of a session: the same token from one request to the next, replaced for another
 *       administrator, brought up to date with the CSRF token and the confirmation.</li>
 *   <li>The root part serving the socket: a route that is not its own refused, the administrator re-read, the session's
 *       cookie, language, HTTPS and CSRF token for the handler, a rotated token sent back; the operations with their
 *       closed lists, the configuration without secrets.</li>
 * </ol>
 *
 *   (D=$(mktemp -d) && mkdir $D/database && ln -s $PWD/src $D/src && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.system.SeparationTest)
 */
public class SeparationTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static String mode(Path p) throws Exception {
        PosixFileAttributes a = Files.readAttributes(p, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        return a.owner().getName() + ":" + a.group().getName() + " " + PosixFilePermissions.toString(a.permissions());
    }

    public static void main(String[] args) throws Exception {
        user();
        daemonLine();
        conditions();
        boolean root = "root".equals(System.getProperty("user.name"));
        boolean userThere = org.daemoxcp.web.util.Shell.run(java.time.Duration.ofSeconds(10), "id", PanelSeparation.USER).success();
        Main.dbManager = new DatabaseManager();
        if (Main.dbManager.check_tables() < 2) { Main.dbManager.create_tables(); Main.dbManager.insert_data_default(); }
        Main.dbManager.ensureAuthTablesExist();
        AuthStore.migrate();
        if (root && userThere) {
            files();
        } else {
            System.out.println("\n== 4-5. SKIPPED: they need root and the user " + PanelSeparation.USER + " (the VM)");
        }
        sessions();
        serving();
        pages();
        forwarding();
        bannedWithRootStuck();
        Main.dbManager.closeAll();
        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static void user() {
        System.out.println("== 1. The web part's user ==");
        String group = "daemoxcp_web:*:1003:";
        check("the panel's: no password, its comment, home and shell, a group of its own with nobody else",
                PanelSeparation.WEB_USER.problem("daemoxcp_web:*:1003:1003::0:0:DaemoxCP Web web part:/nonexistent:/usr/sbin/nologin", group) == null);
        check("  someone else's comment: not the panel's", PanelSeparation.WEB_USER.problem(
                "daemoxcp_web:*:1003:1003::0:0:Someone:/nonexistent:/usr/sbin/nologin", group) != null);
        check("  a password: not the panel's", PanelSeparation.WEB_USER.problem(
                "daemoxcp_web:$6$abc:1003:1003::0:0:DaemoxCP Web web part:/nonexistent:/usr/sbin/nologin", group) != null);
        check("  a shell: not the panel's", PanelSeparation.WEB_USER.problem(
                "daemoxcp_web:*:1003:1003::0:0:DaemoxCP Web web part:/nonexistent:/bin/sh", group) != null);
        check("  uid 0: not the panel's", PanelSeparation.WEB_USER.problem(
                "daemoxcp_web:*:0:1003::0:0:DaemoxCP Web web part:/nonexistent:/usr/sbin/nologin", group) != null);
        check("  another member in its group: it would read the panel's files", PanelSeparation.WEB_USER.problem(
                "daemoxcp_web:*:1003:1003::0:0:DaemoxCP Web web part:/nonexistent:/usr/sbin/nologin", "daemoxcp_web:*:1003:www") != null);
    }

    static void daemonLine() throws Exception {
        System.out.println("\n== The jar copied under a closed umask ==");
        Path copied = Files.createTempFile("panel", ".jar");
        Files.setPosixFilePermissions(copied, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        PanelSeparation.openJar(copied);
        check("0600: every user may read it now, nobody else may write", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(copied)).equals("rw-r--r--"));
        Files.setPosixFilePermissions(copied, java.nio.file.attribute.PosixFilePermissions.fromString("r-xr-xr-x"));
        PanelSeparation.openJar(copied);
        check("already readable: left as it is", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(copied)).equals("r-xr-xr-x"));
        Files.setPosixFilePermissions(copied, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        Path toIt = copied.resolveSibling(copied.getFileName() + ".link");
        Files.createSymbolicLink(toIt, copied);
        PanelSeparation.openJar(toIt);
        PanelSeparation.openJar(copied.resolveSibling("not-there.jar"));
        check("a link is not followed, a missing file is no error", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(copied)).equals("rw-------"));
        Files.delete(toIt);
        Files.delete(copied);
        String workPart = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/WorkPart.java"));
        check("  the work part opens it too, before it asks whether its user reads it (started from the terminal menu, the web part prepares nothing)",
                workPart.contains("PanelSeparation.openJar(Path.of(jar));")
                && workPart.indexOf("PanelSeparation.openJar(Path.of(jar));") < workPart.indexOf("\"/bin/test\", \"-r\", jar"));

        System.out.println("\n== 2. The daemon(8) line and the wait ==");
        List<String> c = PanelSeparation.command("/usr/local/openjdk25/bin/java", "/home/panel/daemoxcp-web.jar");
        check("daemon(8) itself as daemoxcp_web, with its group only (" + c.subList(0, 8) + ")",
                c.subList(0, 8).equals(List.of("/usr/sbin/chroot", "-u", "daemoxcp_web", "-g", "daemoxcp_web", "-G", "daemoxcp_web", "/")));
        check("  back in the panel's folder, with HOME, USER, SHELL of the user", c.contains("/usr/bin/env") && c.contains("-C")
                && c.contains("HOME=/nonexistent") && c.contains("USER=daemoxcp_web") && c.contains("SHELL=/usr/sbin/nologin"));
        check("  restarted if it dies, its title, its pids in its own folder", c.contains("-r") && c.contains("-t") && c.contains("daemoxcp-web-part")
                && c.contains(PanelSeparation.supervisorPid().toString()) && c.contains(PanelSeparation.webPid().toString()));
        check("  the jar with --web-part, never the switch of the separation", c.get(c.size() - 1).equals("--web-part")
                && c.stream().noneMatch(a -> a.startsWith("-Ddaemoxcp.web.separation")));
        int jarAt = c.indexOf("-jar");
        check("  IPv6 first or not, as the root part chose it, before the jar: the web part asks route nothing (" + Outbound.forWebPart() + ")",
                jarAt > 0 && c.subList(0, jarAt).containsAll(Outbound.forWebPart())
                        && c.stream().filter(a -> a.startsWith("-Ddaemoxcp.web.outbound=")).count() == 1);
        // The JVM's java (01/12/2026: the process's path from the kernel came back empty at a boot, and the panel stopped).
        var keepHome = PanelSeparation.javaHome;
        var keepCommand = PanelSeparation.processCommand;
        try {
            String own = Path.of(System.getProperty("java.home"), "bin", "java").toString();
            PanelSeparation.processCommand = java.util.Optional::empty;
            check("java found from the JVM's own java.home, though the kernel gives no path for the process: " + PanelSeparation.javaPath(),
                    own.equals(PanelSeparation.javaPath()));
            PanelSeparation.javaHome = () -> "/nonexistent";
            PanelSeparation.processCommand = () -> java.util.Optional.of(own);
            check("  java.home without a java: the process's path", own.equals(PanelSeparation.javaPath()));
            PanelSeparation.processCommand = java.util.Optional::empty;
            check("  neither: none (the panel then stays in one process, said)", PanelSeparation.javaPath() == null);
        } finally {
            PanelSeparation.javaHome = keepHome;
            PanelSeparation.processCommand = keepCommand;
        }
        try {
            String src = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/PanelSeparation.java"));
            check("the start uses the jar and java the preparation found, and an error of its own is a reason, not the panel's end",
                    src.contains("String java = preparedJava != null ? preparedJava : javaPath()") && src.contains("} catch (RuntimeException e) {")
                            && src.contains("why = \"the web part could not be started: \" + e;"));
        } catch (java.io.IOException e) {
            check("the sources read: " + e, false);
        }
        check("a supervisor is recognised by its title and its user", PanelSeparation.recognisedSupervisor(42, "daemoxcp_web", "daemon: daemoxcp-web-part[43] (daemon)", "daemoxcp_web") == 42
                && PanelSeparation.recognisedSupervisor(42, "root", "daemon: daemoxcp-web-part[43] (daemon)", "daemoxcp_web") == -1
                && PanelSeparation.recognisedSupervisor(42, "daemoxcp_web", "daemon: something[43]", "daemoxcp_web") == -1);
        int[] calls = {0};
        check("the wait: answering at the third look", PanelSeparation.waitForWeb(new PanelSeparation.Probe() {
            public int supervisor() { return 7; }
            public boolean answering() { return ++calls[0] >= 3; }
        }, 10, () -> { }) == null);
        check("  no supervisor three times running: gone", PanelSeparation.GONE.equals(PanelSeparation.waitForWeb(new PanelSeparation.Probe() {
            public int supervisor() { return -1; }
            public boolean answering() { return false; }
        }, 10, () -> { })));
        check("  never answering: silent", PanelSeparation.SILENT.equals(PanelSeparation.waitForWeb(new PanelSeparation.Probe() {
            public int supervisor() { return 7; }
            public boolean answering() { return false; }
        }, 5, () -> { })));
    }

    static void conditions() {
        System.out.println("\n== 3. The conditions ==");
        System.setProperty("daemoxcp.web.separation", "off");
        try {
            String why = PanelSeparation.prepare(2096);
            check("switched off by hand: one process, and why (" + why + ")", why != null && (why.contains("switched off") || why.contains("not running as root")));
        } finally {
            System.clearProperty("daemoxcp.web.separation");
        }
        if ("root".equals(System.getProperty("user.name"))) {
            String why = PanelSeparation.prepare(443);
            check("a port below 1024: one process, only root can open it (" + why + ")", why != null && why.contains("below 1024"));
        } else {
            check("not root: one process", PanelSeparation.prepare(2096).contains("not running as root"));
        }
    }

    static void files() throws Exception {
        System.out.println("\n== 4. The files ==");
        Path savedPanel = PanelSeparation.panelDir, savedRun = PanelSeparation.runDir;
        Path cwd = Path.of("").toAbsolutePath();
        Path run = Files.createTempDirectory("sep-run");
        try {
            PanelSeparation.panelDir = cwd;
            PanelSeparation.runDir = run.resolve("run");
            // The test's folder stands for /home/panel, which is 0755: the web part crosses it (mktemp made it 0700).
            Files.setPosixFilePermissions(cwd, PosixFilePermissions.fromString("rwx--x--x"));
            Files.createDirectories(cwd.resolve("config"));
            org.daemoxcp.web.security.PanelSecrets.setMysqlRootPassword("Root-Pw-1");
            org.daemoxcp.web.security.PanelSecrets.setSmtpPassword("Smtp-Pw-2");
            String why = PanelSeparation.prepareFiles();
            check("prepared (" + why + ")", why == null);
            check("the socket's folder root:daemoxcp_web 0750, the web part's own folder its own",
                    mode(PanelSeparation.runDir).equals("root:daemoxcp_web rwxr-x---") && mode(PanelSeparation.webRunDir()).equals("daemoxcp_web:daemoxcp_web rwxr-x---"));
            check("database/ root's alone, 0700: the web part opens no database (stage 6)", mode(cwd.resolve("database")).equals("root:wheel rwx------"));
            check("  the panel's database stays root's alone", mode(cwd.resolve("database/daemoxcp-web.db")).startsWith("root:")
                    && mode(cwd.resolve("database/daemoxcp-web.db")).endsWith("rw-------"));
            check("database/auth/ and the sign-in's database root's too: the root part signs in",
                    mode(cwd.resolve("database/auth")).equals("root:wheel rwx------") && mode(cwd.resolve("database/auth/auth.db")).equals("root:wheel rw-------"));
            check("config/ 0750 root:daemoxcp_web, the root part's secrets 0600 root, the web part's 0640 root:daemoxcp_web",
                    mode(cwd.resolve("config")).equals("root:daemoxcp_web rwxr-x---")
                            && mode(cwd.resolve("config/panel-secrets.properties")).matches("root:\\S+ rw-------")
                            && !mode(cwd.resolve("config/panel-secrets.properties")).contains("daemoxcp_web")
                            && mode(cwd.resolve("config/web-secrets.properties")).equals("root:daemoxcp_web rw-r-----"));
            check("what the web part can read, as the web part: its secrets only; not the sign-in's database, the panel's, root's secrets",
                    !PanelSeparation.asUser("/bin/test", "-r", cwd.resolve("database/auth/auth.db").toString())
                            && PanelSeparation.asUser("/bin/test", "-r", cwd.resolve("config/web-secrets.properties").toString())
                            && !PanelSeparation.asUser("/bin/test", "-r", cwd.resolve("database/daemoxcp-web.db").toString())
                            && !PanelSeparation.asUser("/bin/test", "-r", cwd.resolve("config/panel-secrets.properties").toString())
                            && !PanelSeparation.asUser("/bin/ls", cwd.resolve("database").toString()));
            check("the second time changes nothing", PanelSeparation.prepareFiles() == null && PanelSeparation.changed.isEmpty());
            // An installation of stage 5: database/ crossable by the web part, the sign-in's database its own.
            PanelSeparation.set(cwd.resolve("database"), "root", PanelSeparation.GROUP, "rwx--x---");
            PanelSeparation.set(cwd.resolve("database/auth"), PanelSeparation.USER, PanelSeparation.GROUP, "rwx------");
            PanelSeparation.set(cwd.resolve("database/auth/auth.db"), PanelSeparation.USER, PanelSeparation.GROUP, "rw-------");
            String back = PanelSeparation.prepareFiles();
            check("an installation of stage 5 (the sign-in's database the web part's) given back to root at the start",
                    back == null && mode(cwd.resolve("database")).equals("root:wheel rwx------") && mode(cwd.resolve("database/auth")).equals("root:wheel rwx------")
                            && mode(cwd.resolve("database/auth/auth.db")).equals("root:wheel rw-------")
                            && !PanelSeparation.asUser("/bin/test", "-r", cwd.resolve("database/auth/auth.db").toString()));

            System.out.println("\n== 5. The web part's secrets file ==");
            Properties web = new Properties();
            try (var r = Files.newBufferedReader(cwd.resolve("config/web-secrets.properties"))) { web.load(r); }
            check("only the TLS key's place: no sign-in key, no SMTP password since stage 6 (" + web.stringPropertyNames() + ")",
                    !web.containsKey("sign_in_key") && !web.containsKey("index_key") && !web.containsKey("code_key") && !web.containsKey("smtp_password")
                            && web.stringPropertyNames().stream().allMatch(k -> k.equals("panel_tls_key")));
            check("  never the data key, nor the MySQL root password", !web.containsKey("data_key") && !web.containsKey("mysql_root_password")
                    && !web.toString().contains("Root-Pw-1"));
            // The lock created again too, now that config/ is root:daemoxcp_web.
            Files.deleteIfExists(cwd.resolve("config/panel-secrets.lock"));
            long before = Files.getLastModifiedTime(cwd.resolve("config/web-secrets.properties")).toMillis();
            Thread.sleep(1100);
            org.daemoxcp.web.security.PanelSecrets.setSmtpPassword("Smtp-Pw-3");
            web = new Properties();
            try (var r = Files.newBufferedReader(cwd.resolve("config/web-secrets.properties"))) { web.load(r); }
            check("  rewritten at every change of the root part's file, still 0640 root:daemoxcp_web, and still no SMTP password",
                    Files.getLastModifiedTime(cwd.resolve("config/web-secrets.properties")).toMillis() > before && !web.containsKey("smtp_password")
                    && mode(cwd.resolve("config/web-secrets.properties")).equals("root:daemoxcp_web rw-r-----"));
            // On FreeBSD a new file takes its folder's group: written in config/ (root:daemoxcp_web), the root part's file
            // and its lock would become root:daemoxcp_web, and every later start would set them back.
            check("  the root part's file and its lock stay root:wheel 0600 (" + mode(cwd.resolve("config/panel-secrets.properties"))
                    + ", " + mode(cwd.resolve("config/panel-secrets.lock")) + ")",
                    mode(cwd.resolve("config/panel-secrets.properties")).equals("root:wheel rw-------")
                    && mode(cwd.resolve("config/panel-secrets.lock")).equals("root:wheel rw-------"));
            String again = PanelSeparation.prepareFiles();
            check("  and the next start has nothing to set (" + PanelSeparation.changed + ")", again == null && PanelSeparation.changed.isEmpty());
        } finally {
            PanelSeparation.panelDir = savedPanel;
            PanelSeparation.runDir = savedRun;
            try (var w = Files.walk(run)) { w.sorted(java.util.Comparator.reverseOrder()).forEach(x -> x.toFile().delete()); }
        }
    }

    static final String UA = "Mozilla/5.0", IP = "203.0.113.10";

    /** A session of the root part for this administrator, as the sign-in makes it: its token. */
    static String newSession(String admin) {
        String t = (String) Main.sessionsManager.Add_Session(UA, IP)[1];
        Main.sessionsManager.setUsername(t, admin);
        return t;
    }

    /** Stage 6: the sessions are the root part's, and the web part is told about one (/op/session), never more. */
    static void sessions() {
        System.out.println("\n== 6. The root part's sessions, and what the web part is told ==");
        Main.sessionsManager = new WebSessions();
        AuthStore.createAdmin("Admin");
        String t = newSession("Admin");
        org.daemoxcp.web.webserver.SessionView.Info i = org.daemoxcp.web.webserver.SessionView.local(t, UA, IP, true);
        check("a session of here: the administrator, the role's permissions, the CSRF token, no confirmation yet", i != null && "Admin".equals(i.admin())
                && i.may("home.view") && i.csrf().equals(Main.sessionsManager.getCsrfToken(t)) && !i.confirmed());
        Main.sessionsManager.markReauthenticated(t);
        check("  confirmed once the administrator confirmed here", org.daemoxcp.web.webserver.SessionView.local(t, UA, IP, true).confirmed());
        check("  another browser: none", org.daemoxcp.web.webserver.SessionView.local(t, "Other/1.0", IP, true) == null);
        JSONObject a = org.daemoxcp.web.webserver.SessionView.answer(new JSONObject().put("token", t).put("user_agent", UA).put("ip", IP));
        check("the answer to the web part: who, the role, the permissions, the CSRF token; nothing of the sign-in's data (" + a.keySet() + ")",
                a.optBoolean("valid") && "Admin".equals(a.optString("admin")) && a.optJSONArray("permissions").toList().contains("home.view")
                        && a.keySet().equals(java.util.Set.of("valid", "admin", "role", "permissions", "csrf", "language", "confirmed", "fresh")));
        // Security review 01/12/2026, F2/F12: a sign-in a few minutes old may add the first passkey; the web part must be told.
        check("  and whether the sign-in is recent, carried to the web part: true just after it", a.optBoolean("fresh") && i.fresh());
        check("  a token of the wrong shape, or of no session: not valid",
                !org.daemoxcp.web.webserver.SessionView.answer(new JSONObject().put("token", "x'y")).optBoolean("valid")
                        && !org.daemoxcp.web.webserver.SessionView.answer(new JSONObject().put("token", "A".repeat(64)).put("user_agent", UA)).optBoolean("valid"));
        String ghost = newSession("Ghost");
        check("  a session whose administrator is gone: not valid, and closed", org.daemoxcp.web.webserver.SessionView.local(ghost, UA, IP, true) == null
                && !Main.sessionsManager.checkExistingSession(ghost, UA, IP));
    }

    /** The web part's question about a session, answered as the root part answers it over the socket (/op/session). */
    static java.util.function.Function<org.daemoxcp.web.webserver.SessionView.Query, JSONObject> rootAnswers() {
        return q -> org.daemoxcp.web.webserver.SessionView.answer(new JSONObject().put("token", q.token())
                .put("user_agent", q.userAgent()).put("ip", q.ip() == null ? "" : q.ip()).put("activity", q.activity()));
    }

    /** The public routes of the root part: the sign-in's, and nothing else (stage 6). */
    static final java.util.Set<String> SIGN_IN_ROUTES = java.util.Set.of("/api/passkeys/authenticate-options", "/api/passkeys/authenticate",
            "/api/login/code/request", "/api/login/code/verify", "/api/login/console/verify", "/logout", "/api/language");

    static void serving() throws Exception {
        System.out.println("\n== 7. The root part serving the socket ==");
        // Since stage 6 a public route of the root part is served with no session: only the sign-in's may be public.
        java.util.Set<String> publicAtRoot = org.daemoxcp.web.webserver.Routes.all().stream()
                .filter(r -> r.access().kind() == org.daemoxcp.web.webserver.Access.Kind.PUBLIC)
                .map(org.daemoxcp.web.webserver.Routes.Route::path)
                .filter(p -> !SSLWebServer.WEB_PART_ROUTES.contains(p)).collect(java.util.stream.Collectors.toSet());
        check("the public routes the root part serves are the sign-in's, and only those " + publicAtRoot, publicAtRoot.equals(SIGN_IN_ROUTES));
        Main.sessionsManager = new WebSessions();
        AuthStore.createAdmin("Admin");
        try (java.sql.Statement st = Main.dbManager.get_connection().createStatement()) {
            st.executeUpdate("UPDATE config SET panel_ip = 'panel.example.net', panel_port = '2096', panel_sessions_prefix = 'Web_Test'");
        }
        SSLWebServer.Mode saved = SSLWebServer.mode;
        SSLWebServer.mode = SSLWebServer.Mode.ROOT_PART;
        try {
            SSLWebServer root = SSLWebServer.forRootPart();
            Object[] seen = new Object[6];
            root.addContext("/stats", org.daemoxcp.web.webserver.Access.api("home.view"), ex -> {
                String cookie = ex.getRequestHeaders().getFirst("Cookie");
                String token = cookie.substring(cookie.indexOf('=') + 1, cookie.indexOf(';'));
                seen[0] = Main.sessionsManager.getUsername(token);
                seen[1] = Main.sessionsManager.getCsrfToken(token);
                seen[2] = ex instanceof com.sun.net.httpserver.HttpsExchange;
                seen[3] = org.daemoxcp.web.i18n.I18n.current();
                seen[4] = token;
                byte[] b = "{\"success\":true}".getBytes();
                ex.sendResponseHeaders(200, b.length);
                try (OutputStream os = ex.getResponseBody()) { os.write(b); }
            });
            root.addContext("/home", org.daemoxcp.web.webserver.Access.page("home.view"), ex -> ex.sendResponseHeaders(200, -1));
            boolean[] systemRan = {false};
            root.addContext("/system_api", org.daemoxcp.web.webserver.Access.api("system.view", "system.manage"), ex -> {
                systemRan[0] = true;
                ex.sendResponseHeaders(200, -1);
            });
            boolean[] signInRan = {false};
            root.addContext("/api/login/code/request", org.daemoxcp.web.webserver.Access.PUBLIC, ex -> {
                signInRan[0] = true;
                ex.sendResponseHeaders(200, -1);
            });
            boolean[] pageRan = {false};
            root.addContext("/mod_vhost", org.daemoxcp.web.webserver.Access.page("home.view"), ex -> {
                pageRan[0] = true;
                ex.sendResponseHeaders(200, -1);
            });
            // A route the root part serves itself (the Sites list's /get_vhosts, until 05/12/2026, now goes on to the work part).
            boolean[] listRan = {false};
            root.addContext("/services_status", org.daemoxcp.web.webserver.Access.api("home.view"), ex -> {
                listRan[0] = true;
                ex.sendResponseHeaders(200, -1);
            });
            AuthStore.createAdmin("Viewer", "", "viewer");
            String admin = newSession("Admin"), viewer = newSession("Viewer"), ghost = newSession("Ghost");
            Path dir = Files.createTempDirectory("sep-sock");
            Path sock = dir.resolve("root.sock");
            RootChannel ch = RootChannel.open(sock, null, null, root::serveForwarded, root::bodyLimit);
            try {
                RootChannel.Request ok = new RootChannel.Request("/stats", "GET", "/stats", null,
                        Map.of("User-agent", UA, "Host", "panel.example.net:2096"), IP, "it", admin, null);
                try (RootChannel.Exchange a = RootChannel.send(sock, ok)) {
                    a.body().readAllBytes();
                    check("a route of the root part served with the browser's session token: status 200 (" + a.head().status() + ")", a.head().status() == 200);
                    check("  the handler sees the administrator, the session's CSRF token, an HTTPS exchange, the language",
                            "Admin".equals(seen[0]) && Main.sessionsManager.getCsrfToken(admin).equals(seen[1]) && Boolean.TRUE.equals(seen[2]) && "it".equals(seen[3]));
                    check("  the session is the browser's own: the same token, no copy", admin.equals(seen[4]));
                }
                check("a route the web part serves itself: refused here", status(sock, "/home", "/home", admin) == 404);
                check("a route that is not the one HttpServer would choose for the path: refused", status(sock, "/stats", "/home", admin) == 404);
                check("an unknown route: refused", status(sock, "/nothing", "/nothing", admin) == 404);
                // Only the route's own path (18/12/2026): until then the root part took "/stats/x" as "/stats", the longest
                // route the path began with, so a web part could have a route's checks run for another path.
                seen[4] = null;
                check("the route at another path: refused (/stats/x, /statsx, /stats/, /st%61ts), the handler never run",
                        status(sock, "/stats", "/stats/x", admin) == 404 && status(sock, "/stats", "/statsx", admin) == 404
                                && status(sock, "/stats", "/stats/", admin) == 404 && status(sock, "/stats", "/st%61ts", admin) == 404
                                && seen[4] == null);
                // RootGate, the closed list, in front of every handler of the root part (stage 4).
                seen[4] = null;
                RootChannel.Request badShape = new RootChannel.Request("/stats", "GET", "/stats", "site=..%2Fx", Map.of("User-agent", UA),
                        IP, "en", admin, null);
                try (RootChannel.Exchange a = RootChannel.send(sock, badShape)) {
                    String said = new JSONObject(new String(a.body().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)).optString("error");
                    check("a value without its shape (site=../x): 400 from the closed list, the handler never run", a.head().status() == 400 && seen[4] == null);
                    check("  said in the request's language (" + said + ")", said.equals(org.daemoxcp.web.i18n.I18n.t("en", "server.access.badShape")));
                }
                RootChannel.Request badShapeIt = new RootChannel.Request("/stats", "GET", "/stats", "site=..%2Fx", Map.of("User-agent", UA),
                        IP, "it", admin, null);
                // The console in English for this one: outside a request the process's language answers (Italian by default).
                org.daemoxcp.web.i18n.I18n.setProcessLanguage("en");
                try (RootChannel.Exchange a = RootChannel.send(sock, badShapeIt)) {
                    String said = new JSONObject(new String(a.body().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)).optString("error");
                    check("  and in Italian for an Italian request, with the console in English", said.equals(org.daemoxcp.web.i18n.I18n.t("it", "server.access.badShape"))
                            && !said.equals(org.daemoxcp.web.i18n.I18n.t("en", "server.access.badShape")));
                } finally {
                    org.daemoxcp.web.i18n.I18n.setProcessLanguage("it");
                }
                check("  a method the route does not use (POST /stats): 400", statusPost(sock, "/stats", admin) == 400 && seen[4] == null);
                check("no session token: 401, the handler never run (nothing else from someone not signed in)",
                        status(sock, "/services_status", "/services_status", "") == 401 && !listRan[0]);
                check("  a token of no session here: 401, whatever the web part could say", status(sock, "/services_status", "/services_status", "A".repeat(64)) == 401 && !listRan[0]);
                check("  the session of an administrator who is gone: 401", status(sock, "/services_status", "/services_status", ghost) == 401 && !listRan[0]);
                String other = admin;
                RootChannel.Request otherBrowser = new RootChannel.Request("/services_status", "GET", "/services_status", null, Map.of("User-agent", "Other/1.0"),
                        IP, "en", other, null);
                try (RootChannel.Exchange a = RootChannel.send(sock, otherBrowser)) {
                    a.body().readAllBytes();
                    check("  the token from another browser: 401", a.head().status() == 401 && !listRan[0]);
                }
                check("  and with the administrator's own session: served (the check's other side)",
                        status(sock, "/services_status", "/services_status", admin) == 200 && listRan[0]);
                // The root part's own check, before any handler: a page would be sent to the sign-in by its handler's
                // check (302); here the root part refuses it itself, whatever comes after it.
                check("  a page of the root part with no session: 401 from the root part itself, before its handler (" + status(sock, "/mod_vhost", "/mod_vhost", "") + ")",
                        status(sock, "/mod_vhost", "/mod_vhost", "") == 401 && !pageRan[0]);
                check("a sign-in route with no session: served, its handler checks the passkey or the code",
                        statusPost(sock, "/api/login/code/request", "") == 200 && signInRan[0]);
                String[] refusal = answerPost(sock, "/system_api", viewer);
                check("a role without the permission: 403 forbidden from the root part's own check (not a confirmation), the handler never run",
                        "403".equals(refusal[0]) && new JSONObject(refusal[1]).optBoolean("forbidden") && !new JSONObject(refusal[1]).optBoolean("confirmation_needed")
                                && !systemRan[0]);
                check("  a change that needs a recent confirmation, without one: refused, the handler never run",
                        statusPost(sock, "/system_api", admin) == 403 && !systemRan[0]);
                Main.sessionsManager.markReauthenticated(admin);
                check("  confirmed in the root part's own session: served (the web part has no say in it)",
                        statusPost(sock, "/system_api", admin) == 200 && systemRan[0]);
                try (java.sql.Statement st = Main.dbManager.get_connection().createStatement()) {
                    st.executeUpdate("UPDATE config SET nginx_installed = 1, php_installed = 0, mysql_installed = 1, kafka_installed = 0");
                }
                JSONObject cfg = RootChannel.operation(sock, "/op/web-config", null);
                check("the configuration for the web part: the cookie's name, no secret", "Web_Test".equals(cfg.optString("cookie_name"))
                        && !cfg.toString().contains("PRIVATE KEY") && !cfg.has("panel_ssl_cert_key"));
                check("  and the installed services for the menu, from the panel's configuration (" + cfg.optJSONArray("installed") + ")",
                        cfg.optJSONArray("installed") != null && cfg.getJSONArray("installed").toList().equals(List.of("nginx", "mysql")));
                check("the banned addresses: the file's text", RootChannel.operation(sock, "/op/banned", null).has("text"));
                JSONObject session = RootChannel.operation(sock, "/op/session", new JSONObject().put("token", admin).put("user_agent", UA).put("ip", IP));
                check("a session asked by the web part: who and with what permissions", session.optBoolean("valid") && "Admin".equals(session.optString("admin")));
                check("  a token of no session: not valid", !RootChannel.operation(sock, "/op/session", new JSONObject().put("token", "B".repeat(64))
                        .put("user_agent", UA)).optBoolean("valid"));
                String pre = RootChannel.operation(sock, "/op/pre-login-token", null).optString("token");
                check("the sign-in page's token: made by the root part, which checks it once", Login.validatePreLoginCsrfToken(pre)
                        && !Login.validatePreLoginCsrfToken(pre));
                check("the web part writes no audit line nor sign-in log any more: those operations are gone",
                        notAnOperation(sock, "/op/audit") && notAnOperation(sock, "/op/auth-log"));

                // Security review 01/12/2026, F57: the root part reads a public route's body only up to its own limit,
                // decided from the route before reading, whatever the web part sends.
                check("the root part's limits: the sign-in and the operations " + RootChannel.PUBLIC_MAX_BODY + " bytes, a route with a session 16 MB, an unknown route the small one",
                        root.bodyLimit("/api/login/code/request") == RootChannel.PUBLIC_MAX_BODY && root.bodyLimit("/op/session") == RootChannel.PUBLIC_MAX_BODY
                                && root.bodyLimit("/stats") == 16L * 1024 * 1024 && root.bodyLimit("/nowhere") == RootChannel.PUBLIC_MAX_BODY);
                signInRan[0] = false;
                // Refused from the head: the root part answers 400 and closes without reading the body, so the sender,
                // still writing it, may see the connection closed instead of the answer.
                int over = postWithBody(sock, "/api/login/code/request", "", (int) RootChannel.PUBLIC_MAX_BODY + 1);
                check("  a sign-in with a body over its limit: refused by the root part (" + (over == -1 ? "closed" : over) + "), the handler never run",
                        (over == 400 || over == -1) && !signInRan[0]);
                check("  at its limit: served", postWithBody(sock, "/api/login/code/request", "", (int) RootChannel.PUBLIC_MAX_BODY) == 200 && signInRan[0]);
                systemRan[0] = false;
                check("  a route with a session and a body of 1 MB: served as before",
                        postWithBody(sock, "/system_api", admin, 1_000_000) == 200 && systemRan[0]);
                // The logout's handler reads its body no further than its limit (1000 characters): before, whole. Its
                // token is in its header (PAGES-SHAPE.md section 14), looked at before the body.
                String goingOut = newSession("Admin");
                FakeExchange logout = new FakeExchange("POST", "/logout", "{\"x\":\"" + "a".repeat(1_000_000) + "\"}");
                logout.requestHeaders.set("Host", "panel.example.net:2096");
                logout.requestHeaders.set("User-Agent", UA);
                logout.ip = IP;
                logout.requestHeaders.add("Cookie", org.daemoxcp.web.webserver.WebConfig.cookieName() + "=" + goingOut);
                logout.withToken(org.daemoxcp.web.Main.sessionsManager.getCsrfToken(goingOut));
                FakeExchange.run(new org.daemoxcp.web.handlers.account.Logout(), logout);
                int unread = logout.getRequestBody().available();
                check("a logout with a body of 1 MB: 413 (" + logout.status + "), read no further (" + unread + " bytes left unread)",
                        logout.status == 413 && unread > 900_000);
            } finally {
                ch.close();
                Files.deleteIfExists(dir);
            }
        } finally {
            SSLWebServer.mode = saved;
        }
    }

    /** An operation the root part does not serve: refused, whatever its body. */
    static boolean notAnOperation(Path sock, String op) {
        try {
            RootChannel.operation(sock, op, new JSONObject().put("actor", "Admin").put("action", "ADMIN_CREATED"));
            return false;
        } catch (java.io.IOException e) {
            return e.getMessage().contains("status 4");
        }
    }

    /** The pages that stay the root part's, and why: /mod_vhost reads the site's nginx file and its certificate files. */
    static final java.util.Set<String> ROOT_PAGES = java.util.Set.of("/mod_vhost");

    /**
     * Stage 2: the web part draws the pages. Every page route is in one of the two lists; in the web part, with no panel
     * database (the web part never opens it), each one comes out with the session's token and the menu of the services
     * the root part says are installed.
     */
    static void pages() throws Exception {
        System.out.println("\n== 8. The pages, drawn by the web part ==");
        List<org.daemoxcp.web.webserver.Routes.Route> pageRoutes = org.daemoxcp.web.webserver.Routes.all().stream()
                .filter(r -> r.access().kind() == org.daemoxcp.web.webserver.Access.Kind.PAGE).toList();
        List<String> neither = pageRoutes.stream().map(org.daemoxcp.web.webserver.Routes.Route::path)
                .filter(p -> !SSLWebServer.WEB_PART_PAGES.contains(p) && !ROOT_PAGES.contains(p)).toList();
        check("every page route is the web part's, but /mod_vhost (" + pageRoutes.size() + " pages; in neither list: " + neither + ")",
                neither.isEmpty() && pageRoutes.size() == SSLWebServer.WEB_PART_PAGES.size() + ROOT_PAGES.size()
                        && java.util.Collections.disjoint(SSLWebServer.WEB_PART_PAGES, ROOT_PAGES)
                        && SSLWebServer.WEB_PART_ROUTES.containsAll(SSLWebServer.WEB_PART_PAGES));
        List<String> notPages = SSLWebServer.WEB_PART_PAGES.stream()
                .filter(p -> pageRoutes.stream().noneMatch(r -> r.path().equals(p))).toList();
        check("  every name in the web part's list is a page route (" + notPages + ")", notPages.isEmpty());

        DatabaseManager savedDb = Main.dbManager;
        SSLWebServer.Mode savedMode = SSLWebServer.mode;
        java.util.function.Supplier<JSONObject> savedSource = org.daemoxcp.web.webserver.WebConfig.useSource(() -> new JSONObject()
                .put("cookie_name", "Web_Pages").put("panel_host", "panel.example.net").put("panel_port", "2096")
                .put("installed", new org.json.JSONArray().put("nginx").put("mysql")));
        Main.dbManager = null;
        SSLWebServer.mode = SSLWebServer.Mode.WEB_PART;
        org.daemoxcp.web.webserver.SessionView.forgetAll();
        org.daemoxcp.web.webserver.SessionView.remote = rootAnswers();
        try {
            String sid = (String) Main.sessionsManager.Add_Session(FakeExchange.UA, FakeExchange.IP)[1];
            Main.sessionsManager.setUsername(sid, "Admin");
            String csrf = Main.sessionsManager.getCsrfToken(sid);
            List<String> bad = new java.util.ArrayList<>(), away = new java.util.ArrayList<>();
            String home = null;
            for (org.daemoxcp.web.webserver.Routes.Route r : pageRoutes) {
                if (!SSLWebServer.WEB_PART_PAGES.contains(r.path())) continue;
                FakeExchange ex = new FakeExchange("GET", r.path(), null);
                ex.requestHeaders.set("Host", "panel.example.net:2096");
                ex.requestHeaders.add("Cookie", "Web_Pages=" + sid);
                FakeExchange.run(SSLWebServer.withLanguage(org.daemoxcp.web.webserver.Access.guard(r.access(), r.handler().get())), ex);
                String body = ex.text(), service = org.daemoxcp.web.content.Layout.serviceOf(r.path());
                if (service != null && !List.of("nginx", "mysql").contains(service)) {
                    away.add(r.path() + " " + ex.status);
                    continue;
                }
                if (ex.status != 200 || !body.contains(csrf) || !"no-store".equals(ex.responseHeaders.getFirst("Cache-Control")))
                    bad.add(r.path() + " " + ex.status);
                if (r.path().equals("/home")) home = body;
            }
            check("each one drawn with no panel database: 200, the session's CSRF token, never cached (" + bad + ")", bad.isEmpty());
            check("  a page of a service this server does not have: not found (" + away + ")", away.contains("/kafka 404")
                    && away.contains("/php_config 404") && away.stream().allMatch(a -> a.endsWith(" 404")));
            check("  the menu from the services the root part says are installed: nginx and MySQL, not PHP nor Kafka",
                    home != null && home.contains("href=\"/virtualhosts\"") && home.contains("href=\"/list_mysql_user_db\"")
                            && !home.substring(0, home.indexOf("<main")).contains("href=\"/kafka\"") && !home.contains("href=\"/php_config\""));
            org.daemoxcp.web.webserver.Routes.Route homeRoute = pageRoutes.stream().filter(r -> r.path().equals("/home")).findFirst().orElseThrow();
            FakeExchange none = new FakeExchange("GET", "/home", null);
            none.requestHeaders.set("Host", "panel.example.net:2096");
            FakeExchange.run(SSLWebServer.withLanguage(org.daemoxcp.web.webserver.Access.guard(homeRoute.access(), homeRoute.handler().get())), none);
            check("  without a session: back to the sign-in page", none.status == 302 && "/index".equals(none.responseHeaders.getFirst("Location")));
            org.daemoxcp.web.webserver.SessionView.remote = q -> new JSONObject().put("valid", false);
            FakeExchange refused = new FakeExchange("GET", "/home", null);
            refused.requestHeaders.set("Host", "panel.example.net:2096");
            refused.requestHeaders.add("Cookie", "Web_Pages=" + "C".repeat(64));
            FakeExchange.run(SSLWebServer.withLanguage(org.daemoxcp.web.webserver.Access.guard(homeRoute.access(), homeRoute.handler().get())), refused);
            check("  a token the root part does not know: back to the sign-in page, whatever the web part has", refused.status == 302);
        } finally {
            org.daemoxcp.web.webserver.SessionView.remote = null;
            org.daemoxcp.web.webserver.SessionView.forgetAll();
            Main.dbManager = savedDb;
            SSLWebServer.mode = savedMode;
            org.daemoxcp.web.webserver.WebConfig.useSource(savedSource);
        }
    }

    /**
     * The web part forwards only the closed list (stage 5): a request without its shape is refused before the socket, with
     * the same answer the root part would give. The socket's folder is an empty one here, so a request that passes the
     * check finds no root part (503): the difference shows where the check happens.
     */
    static void forwarding() throws Exception {
        System.out.println("\n== 8b. The web part forwards only the closed list ==");
        DatabaseManager savedDb = Main.dbManager;
        SSLWebServer.Mode savedMode = SSLWebServer.mode;
        Path savedRun = PanelSeparation.runDir;
        java.util.function.Supplier<JSONObject> savedSource = org.daemoxcp.web.webserver.WebConfig.useSource(() -> new JSONObject()
                .put("cookie_name", "Web_Forward").put("panel_host", "panel.example.net").put("panel_port", "2096"));
        Path run = Files.createTempDirectory("no-root-part");
        Main.dbManager = null;
        SSLWebServer.mode = SSLWebServer.Mode.WEB_PART;
        PanelSeparation.runDir = run;
        org.daemoxcp.web.webserver.SessionView.forgetAll();
        org.daemoxcp.web.webserver.SessionView.remote = rootAnswers();
        try {
            String sid = (String) Main.sessionsManager.Add_Session(FakeExchange.UA, FakeExchange.IP)[1];
            Main.sessionsManager.setUsername(sid, "Admin");
            java.util.function.BiFunction<String, String, FakeExchange> ask = (method, uri) -> {
                String path = java.net.URI.create(uri).getPath();
                org.daemoxcp.web.webserver.Routes.Route r = org.daemoxcp.web.webserver.Routes.all().stream()
                        .filter(x -> x.path().equals(path)).findFirst().orElseThrow();
                FakeExchange ex = new FakeExchange(method, uri, method.equals("GET") ? null : "{}");
                ex.requestHeaders.set("Host", "panel.example.net:2096");
                ex.requestHeaders.add("Cookie", "Web_Forward=" + sid);
                try {
                    FakeExchange.run(SSLWebServer.forwarding(r.path(), r.access()), ex);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
                return ex;
            };
            check("a request of the list, as a page sends it: on to the socket (no root part here: 503)", ask.apply("GET", "/stats").status == 503);
            FakeExchange bad = ask.apply("GET", "/files_api?action=list&site=..%2Fx");
            String said = new JSONObject(bad.text()).optString("error");
            check("a site named ../x: 400 from the web part, never at the socket (" + said + ")", bad.status == 400
                    && (said.equals(org.daemoxcp.web.i18n.I18n.t("it", "server.access.badShape")) || said.equals(org.daemoxcp.web.i18n.I18n.t("en", "server.access.badShape"))));
            check("  with the panel's headers (no-store, nosniff)", "nosniff".equals(bad.responseHeaders.getFirst("X-Content-Type-Options")));
            check("a method the route does not use (POST /stats): 400, not at the socket", ask.apply("POST", "/stats").status == 400);
            FakeExchange anonymous = new FakeExchange("GET", "/stats", null);
            anonymous.requestHeaders.set("Host", "panel.example.net:2096");
            FakeExchange.run(SSLWebServer.forwarding("/stats", org.daemoxcp.web.webserver.Routes.all().stream()
                    .filter(x -> x.path().equals("/stats")).findFirst().orElseThrow().access()), anonymous);
            check("  without a session, as before: 401, before the shape", anonymous.status == 401);
            FakeExchange signIn = new FakeExchange("POST", "/api/login/code/request", "{\"email\":\"admin@example.net\"}");
            signIn.requestHeaders.set("Host", "panel.example.net:2096");
            FakeExchange.run(SSLWebServer.forwarding("/api/login/code/request", org.daemoxcp.web.webserver.Access.PUBLIC), signIn);
            check("a sign-in with no session: on to the root part, which signs in (no root part here: 503)", signIn.status == 503);
            answeredAlways();
            publicLimits();
        } finally {
            org.daemoxcp.web.webserver.SessionView.remote = null;
            org.daemoxcp.web.webserver.SessionView.forgetAll();
            Main.dbManager = savedDb;
            SSLWebServer.mode = savedMode;
            PanelSeparation.runDir = savedRun;
            org.daemoxcp.web.webserver.WebConfig.useSource(savedSource);
            Files.deleteIfExists(run);
        }
    }

    /**
     * A request is never left without an answer (12/12/2026): a handler's exception made the JDK's server close the
     * connection with no answer and nothing in the log, the browser seeing only a connection cut. Now a 500 with the
     * generic text, the exception's text never in it, the route
     * and the exception in the log; an answer already started is left as it is; the exchange closed in every case.
     */
    static void answeredAlways() throws Exception {
        System.out.println("\n== 8d. A request never left without an answer ==");
        java.util.Set<String> generic = java.util.Set.of(org.daemoxcp.web.i18n.I18n.t("it", "server.common.internalError"),
                org.daemoxcp.web.i18n.I18n.t("en", "server.common.internalError"));
        java.util.List<String> logged = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        java.util.logging.Logger log = java.util.logging.Logger.getLogger(SSLWebServer.class.getName());
        java.util.logging.Handler catcher = new java.util.logging.Handler() {
            @Override public void publish(java.util.logging.LogRecord r) { logged.add(r.getLevel() + " " + r.getMessage()); }
            @Override public void flush() { }
            @Override public void close() { }
        };
        log.addHandler(catcher);
        try {
            FakeExchange thrown = new FakeExchange("GET", "/x", null);
            SSLWebServer.answered("/x", ex -> { throw new IllegalStateException("broken at /var/db/secret-place"); }).handle(thrown);
            String said = thrown.status == 500 ? new JSONObject(thrown.text()).optString("error") : "";
            check("a handler that throws: 500 with the generic text (" + said + "), not its message, closed",
                    thrown.status == 500 && generic.contains(said) && !thrown.text().contains("secret-place") && thrown.closed);
            check("  with the panel's headers (nosniff)", "nosniff".equals(thrown.responseHeaders.getFirst("X-Content-Type-Options")));
            check("  and the route, the exception's kind and message in the log", logged.stream().anyMatch(l -> l.startsWith("WARNING")
                    && l.contains("[/x]") && l.contains("IllegalStateException") && l.contains("secret-place")));
            FakeExchange io = new FakeExchange("GET", "/y", null);
            SSLWebServer.answered("/y", ex -> { throw new java.io.IOException("disk gone"); }).handle(io);
            check("  an IOException before any answer: 500 too", io.status == 500 && generic.contains(new JSONObject(io.text()).optString("error")) && io.closed);
            FakeExchange started = new FakeExchange("GET", "/z", null);
            SSLWebServer.answered("/z", ex -> {
                ex.sendResponseHeaders(200, 10);
                ex.getResponseBody().write("abc".getBytes(StandardCharsets.UTF_8));
                throw new IllegalStateException("cut");
            }).handle(started);
            check("an answer already started: left as it is (200, its bytes, nothing added), closed",
                    started.status == 200 && started.text().equals("abc") && started.closed);
            FakeExchange fine = new FakeExchange("GET", "/ok", null);
            SSLWebServer.answered("/ok", ex -> {
                byte[] b = "fine".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, b.length);
                ex.getResponseBody().write(b);
            }).handle(fine);
            check("  a handler that answers: its answer as it is, closed", fine.status == 200 && fine.text().equals("fine") && fine.closed);
            // Through the web part's forwarding: a body that cannot be read (the reading throws) before the root part.
            FakeExchange cut = new FakeExchange("POST", "/api/login/code/request", "{}");
            cut.requestHeaders.set("Host", "panel.example.net:2096");
            cut.setStreams(new java.io.InputStream() {
                @Override public int read() { throw new IllegalStateException("unreadable body"); }
                @Override public int read(byte[] b, int off, int len) { throw new IllegalStateException("unreadable body"); }
            }, null);
            SSLWebServer.forwarding("/api/login/code/request", org.daemoxcp.web.webserver.Access.PUBLIC).handle(cut);
            check("the web part's forwarding, a failure on the way: 500 with the generic text, closed (was: closed with no answer)",
                    cut.status == 500 && generic.contains(new JSONObject(cut.text()).optString("error")) && !cut.text().contains("unreadable") && cut.closed);
            check("  every answer above given before the exchange was closed, never after",
                    !thrown.sentAfterClose && !io.sentAfterClose && !started.sentAfterClose && !fine.sentAfterClose && !cut.sentAfterClose);
            // Every route the server answers itself goes through it: each of its contexts is answered(...) or forwarding(...),
            // which is answered(...) outside everything else.
            String server = Files.readString(Path.of("src/main/java/org/daemoxcp/web/webserver/SSLWebServer.java"));
            List<String> contexts = server.lines().filter(l -> l.contains("server.createContext(")).toList();
            check("every context of the server through it (" + contexts.size() + ": " + contexts.stream().map(String::trim).toList() + ")",
                    contexts.size() == 2 && contexts.stream().allMatch(l -> l.contains("createContext(path, answered(path, ") || l.contains("createContext(path, forwarding(path, access))"))
                    // Since 18/12/2026 the path checked first (onlyItsPath), inside answered(...): ExactRoutesTest
                    && server.contains("return answered(route, onlyItsPath(route, access, withLanguage(refuseBanned("
                            + "exchange -> forward(exchange, route, access)))));"));
        } finally {
            log.removeHandler(catcher);
        }
    }

    /**
     * A sign-in request as anyone sends it, from this address, with this body, through the web part. The handler is called
     * as it is, not through FakeExchange.run: that one swaps System.out, and several at once leave it silenced.
     */
    static FakeExchange signIn(String ip, String body) throws Exception {
        FakeExchange ex = new FakeExchange("POST", "/api/login/code/request", body);
        ex.requestHeaders.set("Host", "panel.example.net:2096");
        ex.ip = ip;
        SSLWebServer.forwarding("/api/login/code/request", org.daemoxcp.web.webserver.Access.PUBLIC).handle(ex);
        return ex;
    }

    /**
     * Security review 01/12/2026, F57: what anyone may send without a session, in the web part. A body longer than
     * RootChannel.PUBLIC_MAX_BODY is refused (413) and read no further, never sent on; and only so many requests at once
     * per client and in all (PublicInFlight), the next answered 503 at once. Here a root part that holds every request
     * until told to answer.
     */
    static void publicLimits() throws Exception {
        System.out.println("\n== 8c. What anyone may send: the body's size, the requests at once ==");
        java.util.concurrent.atomic.AtomicInteger reached = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.CountDownLatch answer = new java.util.concurrent.CountDownLatch(1);
        RootChannel root = RootChannel.open(PanelSeparation.socket(), null, null, (req, ex) -> {
            if (req.operation()) {
                // The web part's own questions (the banned addresses): answered at once, not counted.
                byte[] b = "{\"text\":\"\"}".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, b.length);
                try (OutputStream os = ex.getResponseBody()) { os.write(b); }
                return;
            }
            reached.incrementAndGet();
            try { answer.await(30, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException e) { return; }
            byte[] b = "{\"success\":true}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(b); }
        });
        int savedPer = org.daemoxcp.web.webserver.PublicInFlight.perClient, savedTotal = org.daemoxcp.web.webserver.PublicInFlight.total;
        java.util.List<Thread> waiting = new java.util.ArrayList<>();
        java.util.List<FakeExchange> held = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        try {
            String big = "{\"email\":\"" + "a".repeat(1_000_000) + "@example.net\"}";
            FakeExchange tooBig = signIn("198.51.100.30", big);
            check("a sign-in with a body over " + RootChannel.PUBLIC_MAX_BODY + " bytes: 413, never sent on, read no further ("
                    + tooBig.getRequestBody().available() + " bytes left unread)",
                    tooBig.status == 413 && reached.get() == 0 && tooBig.getRequestBody().available() > 0);

            org.daemoxcp.web.webserver.PublicInFlight.perClient = 2;
            org.daemoxcp.web.webserver.PublicInFlight.total = 5;
            java.util.function.Consumer<String> hold = ip -> {
                Thread t = Thread.ofVirtual().start(() -> {
                    try { held.add(signIn(ip, "{\"email\":\"admin@example.net\"}")); } catch (Exception e) { throw new IllegalStateException(e); }
                });
                waiting.add(t);
            };
            java.util.function.IntPredicate reachedAll = n -> {
                long until = System.currentTimeMillis() + 10_000;
                while (reached.get() < n && System.currentTimeMillis() < until) {
                    try { Thread.sleep(20); } catch (InterruptedException e) { return false; }
                }
                return reached.get() == n;
            };
            String email = "{\"email\":\"admin@example.net\"}";
            hold.accept("203.0.113.70");
            hold.accept("203.0.113.70");
            check("two requests at once from one client (the limit per client, here 2): both at the root part", reachedAll.test(2));
            FakeExchange third = signIn("203.0.113.70", email);
            check("  a third from the same client: 503 at once, with Retry-After and the reason, never sent on",
                    third.status == 503 && "5".equals(third.responseHeaders.getFirst("Retry-After")) && reached.get() == 2
                            && (third.text().contains(org.daemoxcp.web.i18n.I18n.t("en", "server.common.busy"))
                                || third.text().contains(org.daemoxcp.web.i18n.I18n.t("it", "server.common.busy"))));
            hold.accept("2001:db8:70::1");
            hold.accept("2001:db8:70::2");
            check("  two from two addresses of one IPv6 /64: at the root part", reachedAll.test(4));
            FakeExchange sameV6 = signIn("2001:db8:70::3", email);
            check("  a third address of that /64: the same client, 503 (4 in all, under the limit of 5)", sameV6.status == 503 && reached.get() == 4);
            hold.accept("198.51.100.71");
            check("  another client: at the root part (5 in all, the limit)", reachedAll.test(5));
            FakeExchange sixth = signIn("192.0.2.72", email);
            check("  over the limit in all: 503 for a new client too", sixth.status == 503 && reached.get() == 5);
            answer.countDown();
            for (Thread t : waiting) t.join(10_000);
            check("  answered, all five: 200 (" + held.stream().map(e -> String.valueOf(e.status)).toList() + "), nothing left in flight",
                    held.size() == 5 && held.stream().allMatch(e -> e.status == 200) && org.daemoxcp.web.webserver.PublicInFlight.inFlight() == 0);
            check("  and the client of before goes on again", signIn("203.0.113.70", email).status == 200);
        } finally {
            answer.countDown();
            org.daemoxcp.web.webserver.PublicInFlight.perClient = savedPer;
            org.daemoxcp.web.webserver.PublicInFlight.total = savedTotal;
            root.close();
        }
    }

    /**
     * The web part's banned addresses come from the root part (/op/banned). The first list is waited for; later, with
     * the root part stuck, the requests answer at once with the list as it was (27/11/2026: before, the request that
     * refreshed it waited for the root part). Since 28/12/2026 the one that finds the list old waits a moment
     * (BannedAddresses.PATIENCE), and once an answer was late no request waits until one comes.
     */
    static void bannedWithRootStuck() throws Exception {
        System.out.println("\n== 9. The banned addresses, with the root part stuck ==");
        java.util.concurrent.atomic.AtomicBoolean stuck = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.function.Supplier<String> savedRemote = BannedAddresses.remote;
        // As the real one: a root part that does not answer within the operation's deadline (here one second) gives null.
        BannedAddresses.remote = () -> {
            long t = System.currentTimeMillis();
            while (stuck.get()) {
                if (System.currentTimeMillis() - t > 1000) return null;
                try { Thread.sleep(50); } catch (InterruptedException e) { return null; }
            }
            return "203.0.113.50\n";
        };
        BannedAddresses.forget();
        try {
            check("the first list from the root part: an address in it is banned, another not",
                    BannedAddresses.isBanned("203.0.113.50") && !BannedAddresses.isBanned("198.51.100.7"));
            stuck.set(true);
            Thread.sleep(2100);
            long t0 = System.nanoTime();
            boolean still = BannedAddresses.isBanned("203.0.113.50");
            long moment = (System.nanoTime() - t0) / 1_000_000;
            // Longer than the two seconds of the list and than the root part's deadline: the next one asks again.
            Thread.sleep(2100);
            t0 = System.nanoTime();
            boolean again = BannedAddresses.isBanned("203.0.113.50");
            long ms = (System.nanoTime() - t0) / 1_000_000;
            check("  the root part stuck: the first request waits a moment (" + moment + " ms), the next one not (" + ms
                    + " ms), with the list as it was", still && again && moment < 700 && ms < 150);
            // Stuck since before the first list (the measure of 27/11/2026: a web part just started, no request yet).
            BannedAddresses.forget();
            t0 = System.nanoTime();
            BannedAddresses.isBanned("203.0.113.50");
            long first = (System.nanoTime() - t0) / 1_000_000;
            Thread.sleep(2100);
            t0 = System.nanoTime();
            BannedAddresses.isBanned("203.0.113.50");
            Thread.sleep(2100);
            BannedAddresses.isBanned("203.0.113.50");
            ms = (System.nanoTime() - t0) / 1_000_000 - 2100;
            check("  stuck before the first list: the first is waited for once (" + first + " ms), the next requests at once ("
                    + ms + " ms)", first >= 900 && ms < 300);
        } finally {
            stuck.set(false);
            BannedAddresses.remote = savedRemote;
            BannedAddresses.forget();
        }
    }

    static int status(Path sock, String route, String path, String token) throws Exception {
        RootChannel.Request r = new RootChannel.Request(route, "GET", path, null, Map.of("User-agent", UA), IP, "en", token, null);
        try (RootChannel.Exchange a = RootChannel.send(sock, r)) {
            a.body().readAllBytes();
            return a.head().status();
        }
    }

    /** The status and the body of a POST with this session token. */
    static String[] answerPost(Path sock, String route, String token) throws Exception {
        RootChannel.Request r = new RootChannel.Request(route, "POST", route, null, Map.of("User-agent", UA), IP, "en", token,
                "{}".getBytes(StandardCharsets.UTF_8));
        try (RootChannel.Exchange a = RootChannel.send(sock, r)) {
            return new String[]{String.valueOf(a.head().status()), new String(a.body().readAllBytes(), StandardCharsets.UTF_8)};
        }
    }

    /**
     * The status of a POST whose body is {@code size} bytes that are not JSON (the closed list checks such a body only for
     * control characters, so only its size counts), with this session token; -1 if the root part closed.
     */
    static int postWithBody(Path sock, String route, String token, int size) {
        RootChannel.Request r = new RootChannel.Request(route, "POST", route, null, Map.of("User-agent", UA, "Content-type", "text/plain"),
                IP, "en", token, "a".repeat(size).getBytes(StandardCharsets.UTF_8));
        try (RootChannel.Exchange a = RootChannel.send(sock, r)) {
            a.body().readAllBytes();
            return a.head().status();
        } catch (Exception e) {
            return -1;
        }
    }

    static int statusPost(Path sock, String route, String token) throws Exception {
        RootChannel.Request r = new RootChannel.Request(route, "POST", route, null, Map.of("User-agent", UA), IP, "en", token,
                "{}".getBytes(StandardCharsets.UTF_8));
        try (RootChannel.Exchange a = RootChannel.send(sock, r)) {
            a.body().readAllBytes();
            return a.head().status();
        }
    }

    static String one(String sql) throws Exception {
        try (java.sql.Statement st = Main.dbManager.get_connection().createStatement(); java.sql.ResultSet r = st.executeQuery(sql)) {
            return r.next() ? r.getString(1) : "";
        }
    }
}
