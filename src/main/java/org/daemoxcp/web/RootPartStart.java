package org.daemoxcp.web;

import java.io.*;
import java.sql.ResultSet;
import org.daemoxcp.web.handlers.kafka.DebeziumTls;
import org.daemoxcp.web.handlers.system.SystemApi;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.scripts.*;
import org.daemoxcp.web.db.DatabaseManager;
import org.daemoxcp.web.webserver.HostCheck;
import org.daemoxcp.web.webserver.SSLWebServer;

/**
 * The root part's start: the panel's database and the repairs of every start, the work part and the web part
 * started, the web server (one process, or the root part of the separated panel).
 *
 * <p>Split out of {@link Main} (CLASS-SPLIT.md, stage 4).
 */
final class RootPartStart {

    private RootPartStart() {}

    /** The periodic report daemon. Static because the shutdown hook must stop it. */
    public static org.daemoxcp.web.system.PeriodicReport report;

    /** How many times the service tries the separation before it stops (fail closed), ten seconds apart. */
    static final int SEPARATION_ATTEMPTS = 6;

    private static volatile Thread workStart;

    /**
     * The root part of the separated panel: the routes registered for the socket, the web part started, the background
     * jobs, and then waiting for a signal. False when the separation cannot start: the reason goes to the log (as
     * information when it was switched off on purpose) and the caller serves everything as one process, as before.
     */
    private static boolean runAsRootPart(int port) {
        String why = org.daemoxcp.web.system.PanelSeparation.prepare(port);
        if (why == null) {
            // The work part (ROOT-REDUCTION.md): its accounts are its own from now on, here only asked to it once moved;
            // it starts beside the web part, and its pages say "not available" until it answers.
            startWorkPart();
            SSLWebServer.mode = SSLWebServer.Mode.ROOT_PART;
            SSLWebServer root = SSLWebServer.forRootPart();
            org.daemoxcp.web.webserver.Routes.register(root);
            why = org.daemoxcp.web.system.PanelSeparation.startWebPart(port, root::serveForwarded, root::bodyLimit);
            if (why == null) {
                report = new org.daemoxcp.web.system.PeriodicReport();
                report.start();
                org.daemoxcp.web.system.ReleaseCheck.start();
                org.daemoxcp.web.system.CloudflareRanges.start();
                // The names of MySQL's list resolved again (MysqlClients), pf's table following them.
                org.daemoxcp.web.system.MysqlClients.start();
                // A connector stopped by a lost connection (a restart of MySQL, a start of the server) runs again (ConnectorRecovery).
                org.daemoxcp.web.system.ConnectorRecovery.start();
                // The certificates of the sites' MySQL accounts before their year ends, not only at the next start.
                org.daemoxcp.web.system.MysqlAccountRenewal.start();
                // The panel's logs set aside past 10 MB while it runs, not only at the next start (PanelLogRotation):
                // here, by the panel the service starts, not by every server a test builds.
                org.daemoxcp.web.system.PanelLogRotation.start();
                awaitWorkPart();
                System.out.println(Main.ANSI_GREEN + org.daemoxcp.web.system.Product.NAME + ": the web part answers on port " + port
                        + " as " + org.daemoxcp.web.system.PanelSeparation.USER + "; this process (root) has no port" + Main.ANSI_RESET);
                // Then, once the start's threads are over, the line the upgrade waits for (StartWork).
                markStarted();
                org.daemoxcp.web.system.StartWork.started();
                Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                    System.out.println(Main.ANSI_YELLOW + "Stopping the panel..." + Main.ANSI_RESET);
                    org.daemoxcp.web.system.StartedMark.clear();
                    if (report != null) report.stop();
                }));
                System.out.println("Listening. To stop it: kill " + ProcessHandle.current().pid());
                System.out.flush();
                try {
                    new java.util.concurrent.CountDownLatch(1).await();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                return true;
            }
            SSLWebServer.mode = SSLWebServer.Mode.LEGACY;
        }
        java.util.logging.Logger log = java.util.logging.Logger.getLogger(Main.class.getName());
        // Switched off on purpose: one process, as root (Main serves it). Any other reason: this attempt failed, and the
        // service does not fall back to root (fail closed): Main tries again, then stops.
        if (why.startsWith("switched off")) log.info("[runAsRootPart] the panel runs as one process, as root: " + why);
        else log.warning("[runAsRootPart] the web part could not start: " + why);
        return false;
    }

    /**
     * The work part, from the root part or from the panel run as one process (ROOT-REDUCTION.md): the moved tables asked
     * to it, and the work part started beside (its user, the root operations' socket, its process: WorkPart.start), its
     * pages "not available" until it answers.
     */
    static void startWorkPart() {
        // Its readers wait for it from the moment they are told to ask it (05/12/2026: in between, one got "not started yet").
        org.daemoxcp.web.system.WorkPart.markStarting();
        org.daemoxcp.web.system.WorkPart.useWorkPartTables(Main.dbManager);
        Thread work = new Thread(org.daemoxcp.web.system.WorkPart::start, "work-part-start");
        work.setDaemon(true);
        work.start();
        workStart = work;
    }

    /**
     * Waits for the work part's start (and the tables it moves) before the line that says the panel has started: the
     * update program (daemoxcp-web-update) reads a start's migrations up to that line, and a move logged after it escaped the
     * first start's list (found on the VM, 29/11/2026). The work part answers within WorkPart.ANSWER_SECONDS or gives up.
     */
    static void awaitWorkPart() {
        Thread t = workStart;
        if (t == null) return;
        try {
            t.join(java.time.Duration.ofSeconds(org.daemoxcp.web.system.WorkPart.ANSWER_SECONDS + 30));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** The whole panel is there, the work part too: without it the mark is not written, and a new Java is not called good. */
    private static void markStarted() {
        if (org.daemoxcp.web.system.WorkPart.active()) org.daemoxcp.web.system.StartedMark.write();
    }

    /**
     * Starts the web server and keeps listening.
     *
     * @return true if the server started, false on any configuration error. The
     *         non-interactive caller makes it its own exit code: without a terminal
     *         nobody reads the red message on screen. On the success path it
     *         does not return: it either keeps listening, or waits for ENTER to stop.
     */
    static boolean startWebServer() {
        org.daemoxcp.web.system.StartedMark.clear();
        // From the menu, whose start wrote pf's rules before the panel's data were typed: the port chosen in option 2 was
        // still closed, and 2096 open (26/12/2026). The service has just written them (startCommon).
        if (!Main.nonInteractive) org.daemoxcp.web.security.PfPolicy.ensure();
        try (ResultSet result_show = Main.dbManager.get_data_config()) {
            if (result_show.next()) {
                String certContent = result_show.getString("panel_ssl_cert");
                String keyContent = Main.dbManager.panelTlsKey();
                Integer port = Integer.parseInt(result_show.getString("panel_port"));
                String ip = result_show.getString("panel_ip");

                // Validate SSL certificates before starting server

                // No certificate: one is generated. The panel speaks only TLS, and
                // before, it exited here with "SSL Certificate is empty": a freshly made
                // installation did not open, and the first thing asked of the administrator
                // was to get a certificate and paste it into a form inside a terminal,
                // before even seeing the login page. The machine makes a self-signed one
                // in two seconds; the real one is added later, with the panel running.
                //
                // Half a pair (certificate without key, or the other way round) is regenerated
                // entirely: a certificate whose key you do not have cannot be used for
                // anything, and keeping it would mean keeping the panel off forever.
                boolean noCert = certContent == null || certContent.trim().isEmpty();
                boolean noKey = keyContent == null || keyContent.trim().isEmpty();
                if (noCert || noKey) {
                    if (!noCert || !noKey)
                        System.out.println(Main.ANSI_YELLOW + "The panel had " + (noKey ? "a certificate without its private key"
                                : "a private key without its certificate") + ": unusable, generating a new pair." + Main.ANSI_RESET);
                    System.out.println(Main.ANSI_YELLOW + "No TLS certificate yet: generating a self-signed one for "
                            + ip + ", valid " + org.daemoxcp.web.security.PanelCertificate.DAYS + " days." + Main.ANSI_RESET);
                    org.daemoxcp.web.security.PanelCertificate.Pair generated =
                            org.daemoxcp.web.security.PanelCertificate.generate(ip);
                    if (generated == null) {
                        System.out.println(Main.ANSI_RED + "ERROR: could not generate the TLS certificate (is openssl there?)." + Main.ANSI_RESET);
                        System.out.println(Main.ANSI_YELLOW + "Put one in from the terminal menu, option 2, and start again." + Main.ANSI_RESET);
                        Main.waitForEnter();
                        return false;
                    }
                    certContent = generated.certificate();
                    keyContent = generated.key();
                    if (!Main.dbManager.savePanelCertificate(certContent, keyContent))
                        // Start anyway: the certificate is in memory and the panel
                        // works. At the next startup another one will be generated,
                        // and this is said.
                        System.out.println(Main.ANSI_RED + "WARNING: the generated certificate was not saved:"
                                + " a new one will be generated at every start." + Main.ANSI_RESET);
                    else
                        System.out.println(Main.ANSI_GREEN + "Self-signed certificate generated and saved."
                                + " The browser will warn that nobody signed it: that is correct."
                                + " Replace it with a real one from the terminal menu, option 2." + Main.ANSI_RESET);
                }

                // Validate certificate format
                if (!certContent.contains("-----BEGIN CERTIFICATE-----")) {
                    System.out.println(Main.ANSI_RED + "ERROR: Invalid SSL Certificate format!" + Main.ANSI_RESET);
                    System.out.println(Main.ANSI_YELLOW + "Certificate must start with '-----BEGIN CERTIFICATE-----'" + Main.ANSI_RESET);
                    Main.waitForEnter();
                    return false;
                }

                // Validate private key format
                if (!keyContent.contains("-----BEGIN PRIVATE KEY-----") &&
                    !keyContent.contains("-----BEGIN RSA PRIVATE KEY-----") &&
                    !keyContent.contains("-----BEGIN EC PRIVATE KEY-----")) {
                    System.out.println(Main.ANSI_RED + "ERROR: Invalid SSL Private Key format!" + Main.ANSI_RESET);
                    System.out.println(Main.ANSI_YELLOW + "Key must start with:" + Main.ANSI_RESET);
                    System.out.println(Main.ANSI_YELLOW + "  - '-----BEGIN PRIVATE KEY-----' (PKCS#8)" + Main.ANSI_RESET);
                    System.out.println(Main.ANSI_YELLOW + "  - '-----BEGIN RSA PRIVATE KEY-----' (RSA)" + Main.ANSI_RESET);
                    System.out.println(Main.ANSI_YELLOW + "  - '-----BEGIN EC PRIVATE KEY-----' (EC/ECDSA)" + Main.ANSI_RESET);
                    Main.waitForEnter();
                    return false;
                }

                // If a maintenance was interrupted by a reboot, the packages
                // were left unlocked: the job's finally does not run if the process dies.
                // Protecting them again is the first thing to do, before serving requests.
                String lockRestore = SystemApi.restoreLocksAfterCrash();
                if (!lockRestore.isEmpty()) System.out.println(lockRestore);
                // Then the rule: the panel's packages locked, except those unlocked on purpose. Now and after each
                // installation from the panel.
                org.daemoxcp.web.system.PackageOrder.lockRule = SystemApi::protectInstalled;
                String policy = new SystemApi().applyLockPolicy();
                if (!policy.isEmpty()) System.out.println(policy);
                // And while the panel runs: a package job that dies halfway (here or in another panel process) gets
                // its locks back and is completed within a minute, not at the next start (UPDATES-LIKE-MAIL.md, 1b).
                if (Main.nonInteractive) org.daemoxcp.web.system.PackageJobWatch.start(() -> SystemApi.restoreLocksAfterCrash(false), SystemApi::goOn);

                // The service, as two processes (PanelSeparation, 27/11/2026): this one stays root with no port, the web
                // part answers on the port as daemoxcp_web. The menu's "start" stays one process.
                // Fail closed (the owner's decision, 28/11/2026): if the separation cannot start, the service does NOT
                // serve the port as root, where a bug before the sign-in would be root on the whole server. It tries
                // again for a minute (a port still held by the process before, a slow web part), then stops and says why;
                // the terminal menu works as always. Only an administrator's own -Ddaemoxcp.web.separation=off keeps
                // the one process, on purpose.
                if (Main.nonInteractive) {
                    for (int attempt = 1; attempt <= SEPARATION_ATTEMPTS; attempt++) {
                        if (runAsRootPart(port)) return true;
                        if (org.daemoxcp.web.system.PanelSeparation.switchedOff()) break;
                        if (attempt < SEPARATION_ATTEMPTS) {
                            try { Thread.sleep(10_000); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                        }
                    }
                    if (!org.daemoxcp.web.system.PanelSeparation.switchedOff()) {
                        String why = org.daemoxcp.web.system.PanelSeparation.notSeparatedReason();
                        java.util.logging.Logger.getLogger(Main.class.getName()).severe("[startWebServer] NOT STARTED: the panel does"
                                + " not serve port " + port + " as root (fail closed): " + why + ". Fix it and run: service daemoxcp_web"
                                + " restart. The terminal menu works as always.");
                        System.err.println(org.daemoxcp.web.system.Product.NAME + " not started: the web part could not run as "
                                + org.daemoxcp.web.system.PanelSeparation.USER + " (" + why + "), and the panel does not serve port "
                                + port + " as root.");
                        System.exit(1);
                    }
                }

                SSLWebServer server = new SSLWebServer(port, certContent, keyContent);
                // One process as root on purpose: the work routes still go to the work part (ROOT-REDUCTION.md).
                startWorkPart();

                // Every route with who may use it (public or with a permission): see Routes.
                // To add a page: one line in Routes.all(), and in Layout.MENU if it goes in the menu.
                org.daemoxcp.web.webserver.Routes.register(server);

                server.start();

                // The periodic report: a daemon that every quarter of an hour checks
                // whether it is time to send. It always starts, even if the report is
                // disabled: it is the one that reads the setting, and so enabling it
                // from the panel takes effect immediately instead of at the next
                // restart of the panel.
                report = new org.daemoxcp.web.system.PeriodicReport();
                report.start();
                // A new version of the panel among the GitHub releases, once a day (it only reports; Updates page).
                org.daemoxcp.web.system.ReleaseCheck.start();
                // Cloudflare's addresses from cloudflare.com, once a day: the trusted proxies and pf's table.
                org.daemoxcp.web.system.CloudflareRanges.start();
                // The names of MySQL's list resolved again (MysqlClients), pf's table following them.
                org.daemoxcp.web.system.MysqlClients.start();
                // A connector stopped by a lost connection (a restart of MySQL, a start of the server) runs again (ConnectorRecovery).
                org.daemoxcp.web.system.ConnectorRecovery.start();
                // The certificates of the sites' MySQL accounts before their year ends, not only at the next start.
                org.daemoxcp.web.system.MysqlAccountRenewal.start();
                // The panel's log set aside past 10 MB while it runs (PanelLogRotation).
                org.daemoxcp.web.system.PanelLogRotation.start();

                awaitWorkPart();
                System.out.println(Main.ANSI_GREEN + org.daemoxcp.web.system.Product.NAME + " server started on port " + port + Main.ANSI_RESET);
                markStarted();
                org.daemoxcp.web.system.StartWork.started();
                if (HostCheck.isWildcardHost(ip)) {
                    // With a wildcard there is no name to type in the browser, and the
                    // Host check can accept only the addresses of this
                    // machine. Say it here, because the alternative is a running panel that
                    // rejects everything, leaving a log line.
                    System.out.println(Main.ANSI_YELLOW + "The panel address is \"" + ip + "\": that means"
                            + " \"listen everywhere\", not a name." + Main.ANSI_RESET);
                    System.out.println(Main.ANSI_YELLOW + "You can reach it only by IP address: "
                            + HostCheck.localAddresses() + Main.ANSI_RESET);
                    System.out.println(Main.ANSI_YELLOW + "To reach it by name (and to use passkeys on that name),"
                            + " set it in the terminal menu, option 2." + Main.ANSI_RESET);
                } else {
                    System.out.println(Main.ANSI_GREEN + "Open your browser and navigate to https://" + org.daemoxcp.web.util.HostLiteral.forUrl(ip) + ":" + port + Main.ANSI_RESET);
                }
                System.out.println();

                if (Main.nonInteractive) {
                    // Here we stay put until a signal arrives: the shutdown hook takes
                    // care of stopping the server. stdin is not read in either of the two forms
                    // it takes without a terminal: closed, readLine() would return at once and
                    // "service daemoxcp_web start" would seem to succeed, leaving the panel
                    // off; an open pipe, it would never return.
                    final SSLWebServer finalServer = server;
                    Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                        System.out.println(Main.ANSI_YELLOW + "Stopping the server..." + Main.ANSI_RESET);
                        org.daemoxcp.web.system.StartedMark.clear();
                        if (report != null) report.stop();
                        finalServer.stop(1);
                    }));
                    System.out.println("Listening. To stop it: kill " + ProcessHandle.current().pid());
                    System.out.flush();
                    try {
                        new java.util.concurrent.CountDownLatch(1).await();
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                    return true;
                }

                System.out.println(Main.ANSI_YELLOW + I18n.tr("console.pressEnterStop") + Main.ANSI_RESET);

                // Wait for Enter key to stop the server
                try {
                    BufferedReader reader = new BufferedReader(new InputStreamReader(System.in));
                    reader.readLine();
                } catch (IOException ignored) {
                    // If input fails, wait indefinitely
                    try { Thread.currentThread().join(); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                }

                // Stop the server and exit
                System.out.println(Main.ANSI_YELLOW + I18n.tr("console.stopping") + Main.ANSI_RESET);
                server.stop(1);
                System.out.println(Main.ANSI_GREEN + I18n.tr("console.stopped") + Main.ANSI_RESET);
                System.exit(0);
                return true;
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
        // No configuration row in the table, or an exception: the server did not start.
        return false;
    }

    /** The installation scripts the menu and the panel run, written again at every start (they may have been lost). */
    private static void writeInstallScripts() {
        new NginxScript().write_file();
        new MysqlScript().write_file();
        new Services().write_file();
        // The creation script of before (the site's file is drawn in Java since VHOST-OVERHAUL.md stage 2): removed.
        try {
            java.nio.file.Path jar = java.nio.file.Path.of(Main.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            java.nio.file.Files.deleteIfExists(jar.resolveSibling("install_scripts").resolve("create_virtualhost.sh"));
        } catch (java.io.IOException | java.net.URISyntaxException e) {
            java.util.logging.Logger.getLogger(Main.class.getName()).warning("[VhostScript] install_scripts/create_virtualhost.sh not removed: " + e.getMessage());
        }
        new SetTimeOnSystem().write_file();
        new KafkaScript().write_file();
    }

    /**
     * The start shared by the menu and the service: the installation scripts (without a window each: they used to
     * be six windows to close, and two more for the tables, before the menu, 24/11/2026), the configuration
     * database, the repairs. True if the database was created now (the menu says so in a window).
     */
    static boolean startCommon() {
        // The running jar's fingerprint, now: an update replaces the file while this process still runs (PanelInfo).
        org.daemoxcp.web.system.PanelInfo.jarSha256();
        writeInstallScripts();
        Main.dbManager = new DatabaseManager();
        // First the jobs going, which write their lines in the database. Named here, so that the class is there at the stop.
        java.util.function.Supplier<java.util.List<String>> stopJobs = org.daemoxcp.web.system.RunningWork::stopAll;
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            for (String s : stopJobs.get()) System.out.println("Stopped with the panel: " + s);
            System.out.println("Shutting down - closing database connections...");
            if (Main.dbManager != null) Main.dbManager.closeAll();
        }));
        boolean created = false;
        // A new installation only: the configuration table missing (ROOT-REDUCTION.md stage 4b; until then a count of
        // two tables, which root's database no longer has since mysql_users moved to the work part).
        if (Main.dbManager.configMissing()) {
            boolean tables = Main.dbManager.create_tables();
            boolean filled = Main.dbManager.insert_data_default();
            created = tables || filled;
        }
        int extra = Main.dbManager.removeExtraConfigRows();
        if (extra > 0) java.util.logging.Logger.getLogger(Main.class.getName()).info("[Migration] DONE: " + extra
                + " default configuration rows removed (every start added one from 29/11/2026 until stage 4b): one row left");
        bootRepairs();
        return created;
    }

    /**
     * What every start does before the menu or the web server, the same in both: the tables the sign-in needs,
     * the migrations (each one checks and does nothing the second time: paths, the Italian comments and cron mark), the secrets that must exist (the MySQL
     * root password is generated if missing), the fail2ban filter and jail, put back if a file got lost, MySQL only
     * from this machine (MysqlListen) and pf letting in only what is needed (PfPolicy, after MySQL: it opens the MySQL
     * port only when MySQL is open to other machines).
     */
    private static void bootRepairs() {
        if ("ipv6-first".equals(org.daemoxcp.web.system.Outbound.chosen()))
            java.util.logging.Logger.getLogger(Main.class.getName()).info("[bootRepairs] no IPv4 default route: the panel's own connections try IPv6 first");
        Main.dbManager.ensureAuthTablesExist();
        org.daemoxcp.web.security.AuthStore.migrate();
        org.daemoxcp.web.system.PathMigration.run();
        // The panel's update program, from this jar (ONE-CLICK-UPDATE.md, stage 2): early, so that a start which fails
        // further on still leaves the program that can update it or take it back.
        org.daemoxcp.web.system.PanelUpdate.ensureAtBoot();
        // The program that updates the Java this panel runs on, with the panel stopped (24/12/2026).
        org.daemoxcp.web.system.JavaUpdate.ensureAtBoot();
        // The panel started with umask 077 however it is started (the owner's choice "A", 30/11/2026): the line in the
        // installed rc.d script, from the next start; the programs it starts get 022 (Shell.CHILD_UMASK).
        org.daemoxcp.web.system.RcService.ensureUmaskAtBoot();
        // Kafka's topics and logs and MySQL's data closed to the other users (30/11/2026): open since their
        // initialisation, and Kafka's segments 0644 whenever rc or the panel starts it with 022.
        org.daemoxcp.web.system.ServiceDataFolders.ensureAtBoot();
        // No hard link to another user's file (28/11/2026): before anything below gives files their owners.
        org.daemoxcp.web.system.HardLinks.ensureAtBoot();
        // No user sees another user's processes (28/11/2026).
        org.daemoxcp.web.system.ProcessVisibility.ensureAtBoot();
        // Who may use crontab: root, the sites' users, the people (28/11/2026).
        org.daemoxcp.web.system.CronAllow.ensure();
        // The page files written in admin_pages/ until CLASS-SPLIT.md stage 2e: the pages live in the jar now.
        org.daemoxcp.web.system.OldPageFiles.run();
        // The web root with a phpinfo() file that the NGINX installer made there until 28/11/2026, served by nothing.
        org.daemoxcp.web.system.NginxDefaultRoot.run();
        // What root wrote in /tmp with a fixed name until 28/11/2026, the certificate challenges a restart leaves, and
        // Kafka's pid files its uninstall left.
        org.daemoxcp.web.system.OldTempFiles.run();
        // The package catalogs a change of branch cut halfway had put aside.
        org.daemoxcp.web.system.PkgBranch.dropCatalogsLeft();
        // Kafka's nightly log cleanup as kafka, not as root (28/11/2026).
        org.daemoxcp.web.system.KafkaLogsCron.ensureAtBoot();
        // The comments and the cron mark the panel wrote in Italian until 25/11/2026 (r26): in English.
        org.daemoxcp.web.system.EnglishComments.run();
        // The sites' keys root's only (28/11/2026).
        org.daemoxcp.web.system.SiteKeys.ensureAtBoot();
        // The copies of the sites' nginx files out of nginx's folder, the last three each (VHOST-OVERHAUL.md stage 1).
        org.daemoxcp.web.system.VhostHistory.ensureAtBoot(java.nio.file.Path.of(org.daemoxcp.web.system.VirtualHost.VHOSTS));
        // The visitors' address behind Cloudflare for every site, and the panel's include folder in nginx.conf even with
        // port 80 off (VHOST-OVERHAUL.md stage 3): before the sites are drawn.
        org.daemoxcp.web.system.NginxRealIp.ensureAtBoot();
        // Every site's nginx file drawn from its settings by the one template (VHOST-OVERHAUL.md stage 2): IPv6, no link
        // to another owner's file, no hidden file, HSTS with caching, as the start added them by text until then.
        org.daemoxcp.web.system.SiteConfig.ensureAtBoot();
        // The sites' certificates from Let's Encrypt renewed by the panel (VHOST-OVERHAUL.md stage 4): 10 minutes after
        // the start, then every day; a TXT record an order left behind removed then.
        org.daemoxcp.web.system.SiteAcme.ensureAtBoot();
        // acme.sh's own log rotated while it is installed (its package's newsyslog line is commented out).
        org.daemoxcp.web.system.AcmeLog.ensureQuietly();
        // nginx's log folder root's, the logs of nginx and PHP readable by nobody else (28/11/2026).
        org.daemoxcp.web.system.ServiceLogs.ensureAtBoot();
        // A reload of PHP-FPM lets each request in flight end (20/12/2026): first, so that every reload after it (the
        // OPcache file's, each isolation's) waits for the requests instead of cutting them.
        org.daemoxcp.web.system.PhpFpmGraceful.ensureAtBoot();
        // No site looks into or empties the other sites' OPcache (28/11/2026).
        org.daemoxcp.web.system.PhpIsolation.ensureAtBoot();
        // Every site isolated (the owner's decision of 28/11/2026), its pool with its limits.
        org.daemoxcp.web.system.SiteUser.ensureAtBoot();
        // Every night, what is more open than it should be in the sites' folders closed (23/12/2026).
        if (Main.nonInteractive) org.daemoxcp.web.system.SitePermissionCheck.ensureAtBoot();
        // The sites' logs rotated every night (VHOST-OVERHAUL.md stage 1), each as its site's user: after the sites got
        // their users. Until 19/12/2026 it ran before, and on a server moving from FreeBSD Web Panel the first start wrote
        // it for no site and the second start for all of them (the rehearsal of the real server's update, try 4).
        org.daemoxcp.web.system.SiteLogs.ensureQuietly();
        // No site takes the whole machine: each site's user at most 100 processes and half the processors (rctl,
        // the owner's decision of 29/11/2026); the kernel's accounting from the next restart if it is off.
        org.daemoxcp.web.system.SiteLimits.ensure();
        org.daemoxcp.web.system.HttpRedirect.ensureAtBoot();
        // The include folder and its line in nginx.conf are NginxRealIp's, above.
        org.daemoxcp.web.system.DefaultTlsServer.ensureAtBoot();
        org.daemoxcp.web.system.CronMoves.moveOldOffMarks();
        org.daemoxcp.web.security.SecretsMigration.run();
        org.daemoxcp.web.security.PanelSecrets.ensureMysqlRootPassword();
        // The folder of MySQL's certificates, which the installer made root:wheel 750 until 25/11/2026 (mysqld could not
        // enter it and MySQL started without TLS), and which the TLS settings gave to mysql until 28/11/2026: root's,
        // mysqld reading through its group, links removed.
        org.daemoxcp.web.system.MysqlSslDir.ensureAtBoot();
        // MySQL's TLS configuration (conf.d/panel-ssl.cnf), which the TLS page wrote root's alone until 05/12/2026 when it
        // was new (the panel's umask): mysqld could not read it and started with certificates of its own. Made readable,
        // and the running MySQL given the panel's certificates without a restart.
        org.daemoxcp.web.system.MysqlTlsConf.ensureAtBoot();
        // MySQL's own certificate the panel's CA's (MYSQL-ACCOUNT-CERTS.md 3.3b, 19/12/2026): Let's Encrypt's or an
        // imported one, which the TLS page took until then, put back once, before the certificates the CA signs below.
        org.daemoxcp.web.handlers.mysql.MysqlServerCertMove.ensureAtBoot();
        // Debezium's stores of before (MYSQL-ACCOUNT-CERTS.md 3.5, 19/12/2026), readable by every user: revoked and
        // removed, DebeziumTls makes new ones in KafkaAuth's turn below. The other client certificates of before (client/,
        // the ones marked exposed, the SSL page's) only once every account has its own and each site its copy, at the end
        // of SiteUserGrants' thread (MysqlSharedCerts.afterAccountsAtBoot, 20/12/2026): a site that read one of them kept
        // MySQL through the move. Then the list of revoked client certificates, in MySQL's configuration and running server.
        org.daemoxcp.web.system.MysqlSharedCerts.storesAtBoot();
        org.daemoxcp.web.system.MysqlCrl.ensureAtBoot();
        // MySQL's socket in its own folder, once moved (PHP-JAILS.md): the folder and /tmp/mysql.sock's link there.
        org.daemoxcp.web.system.MysqlSocket.ensureAtBoot();
        // Not from a menu opened beside the one that is putting a MySQL back: that file is in use then.
        if (Main.nonInteractive) org.daemoxcp.web.system.MysqlReinstall.leftoversAtBoot();
        // The PHP versions' jails running (PHP-JAILS.md): rc starts them at boot, this starts one that is not.
        org.daemoxcp.web.system.PhpJails.ensureAtBoot();
        // The sites' FTP server, only where it was turned on: its jail with the programs of now, the users' files as this
        // version writes them (24/12/2026). Before pf's rules, which let its ports in. Not from a menu opened beside the
        // running panel: its lock is not this program's, and a user stopped there meanwhile would be written back.
        if (Main.nonInteractive) org.daemoxcp.web.system.FtpServer.ensureAtBoot();
        org.daemoxcp.web.system.Fail2ban.setup();
        org.daemoxcp.web.system.MysqlListen.ensureAtBoot();
        org.daemoxcp.web.security.PfPolicy.ensure();
        // The site backups, the SQL dumps and the SQL files to import readable by root only (26/11/2026): they were
        // 0755 folders with 0644 files under /home/panel, readable by every site's PHP.
        org.daemoxcp.web.system.SiteFiles.privateFoldersAtBoot();
        // Only at the service's start: the menu opens beside a running panel, which may be making one (23/12/2026).
        if (Main.nonInteractive) for (java.nio.file.Path copies : org.daemoxcp.web.system.SiteFiles.privateFolders()) org.daemoxcp.web.system.HalfMade.clean(copies);
        // The copies and the archives of the sites' files that the stop of before cut halfway.
        if (Main.nonInteractive) org.daemoxcp.web.system.SiteFiles.leftoversAtBoot();
        // The copies of /etc the FreeBSD upgrade's preparation keeps readable by root only (security review 01/12/2026,
        // F10): until then 0644 in 0755 folders, with root's password hash and the SSH host's keys.
        org.daemoxcp.web.system.UpgradeCopies.ensureAtBoot();
        // Debezium's plugin readable by Kafka Connect, which Kafka's installer run under umask 077 made root's only
        // (30/11/2026); Connect restarted if it was running without it, and waited for. Before KafkaAuth, which takes
        // the Kafka turn in a thread, and before the look at Connect below.
        org.daemoxcp.web.system.DebeziumPluginRights.ensureAtBoot();
        // Kafka's password, then the connectors of before in the same thread and turn, one after the other: Debezium's
        // keystore out of MySQL's folder, with a password of its own (26/11/2026); their schema history with Kafka's
        // password, which Connect takes only once it can open their keystore; then a MySQL user of their own instead of
        // a site's (19/12/2026).
        org.daemoxcp.web.system.KafkaAuth.startAtBoot(() -> {
            DebeziumTls.migrateTls();
            org.daemoxcp.web.system.KafkaAuth.moveConnectors();
            org.daemoxcp.web.system.ConnectorOwnUsers.moveAll();
        });
        // The sites' MySQL users without REPLICATION and RELOAD on every database (26/11/2026), in the background:
        // Connect may take minutes to answer, and the users a connector logs in with are kept. After KafkaAuth's start,
        // which it waits for: a connector of before has its own user by then, and its site's user loses those rights.
        // Then each account's own certificate, and last the client certificates of before revoked (see above).
        org.daemoxcp.web.system.SiteUserGrants.startAtBoot(Main.nonInteractive);
        // Kafka Connect back after a restart of the server (29/11/2026): at boot it starts before Kafka listens and exits.
        org.daemoxcp.web.system.KafkaConnectAtBoot.startAtBoot();
        // Debezium's certificate of the CA in use: a CA made again before 30/11/2026 left it of the old one.
        DebeziumTls.ensureCurrentCaInBackground("at start");
    }
}
