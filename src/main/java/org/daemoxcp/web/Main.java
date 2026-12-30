package org.daemoxcp.web;

import org.daemoxcp.web.db.DatabaseManager;
import org.daemoxcp.web.webserver.WebSessions;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

public class Main {

    // External commands start with fork(), not with jspawnhelper. With the default mechanism
    // every command goes through jspawnhelper, which checks that it is the same version as the
    // JVM in memory: as soon as pkg upgrades the JDK under the running panel, every launch fails
    // ("Failed to exec spawn helper") and the panel cannot read anything until it is
    // restarted. Tested on FreeBSD 15.1 with openjdk25 25.0.2 -> 25.0.4: with FORK the commands
    // keep starting. The property is read only once, at the first process launched:
    // that is why it is here, before anything else.
    static {
        if (System.getProperty("jdk.lang.Process.launchMechanism") == null)
            System.setProperty("jdk.lang.Process.launchMechanism", "FORK");
        // On a server without IPv4, Java tries IPv6 first (Outbound). Java reads this once, the first time it resolves
        // a name: here, before anything opens a connection, and after the line above, because it runs route.
        org.daemoxcp.web.system.Outbound.choose();
    }
    public static DatabaseManager dbManager;
    public static WebSessions sessionsManager;

    public static void createDirectoryIfNotExists(String directoryPath) throws IOException {
        Path path = Paths.get(directoryPath);

        if (Files.exists(path)) {
            // Already there: nothing to say (it used to print a line at every start).
            if (!Files.isDirectory(path))
                throw new IOException("A file with the same name already exists: " + directoryPath);
        } else {
            try {
                Files.createDirectories(path);
                System.out.println("Directory created successfully: " + directoryPath);
            } catch (IOException e) {
                throw new IOException("Failed to create directory: " + directoryPath, e);
            }
        }
    }

    // ANSI color codes
    // Colours only on a terminal. The service (rc.d) sends the output to panel.log, where the escape codes
    // were written as they are ("[32m...[0m") on every line. Since Java 22 System.console() is not null even
    // without a terminal: isTerminal() is what tells (24/11/2026).
    private static final boolean COLOURS = System.console() != null && System.console().isTerminal();
    static final String ANSI_RESET = COLOURS ? "\u001B[0m" : "";
    static final String ANSI_RED = COLOURS ? "\u001B[31m" : "";
    static final String ANSI_GREEN = COLOURS ? "\u001B[32m" : "";
    static final String ANSI_YELLOW = COLOURS ? "\u001B[33m" : "";

    /**
     * True when there is nobody who can press a key: started from rc.d, from cron, from a
     * runner, or an `ssh host 'java ...'` without -t.
     *
     * It is class state and not a parameter: what the start repairs only for the service reads it too.
     *
     * The terminal decides it, not the command line: Console.isTerminal() is true only if
     * stdin AND stdout are a tty, so even a `| tail` switches it off. --web forces it anyway,
     * because it means "be the service" even if whoever launches it has a terminal in front.
     */
    static boolean nonInteractive = !hasTerminal();

    private static boolean hasTerminal() {
        java.io.Console console = System.console();
        return console != null && console.isTerminal();
    }

    public static void main(String[] args) throws InterruptedException, IOException {
        // The log lines in English in every process, whatever the terminal's language (EnglishLogFormat).
        org.daemoxcp.web.util.EnglishLogFormat.install();
        // The web part of the separated panel (PanelSeparation, 27/11/2026): it runs as daemoxcp_web, started by the
        // root part, and does none of what follows (folders, repairs, the panel's database).
        for (String a : args) if ("--web-part".equals(a)) { System.exit(WebPartMain.runWebPart()); return; }
        // The work part (ROOT-REDUCTION.md, 29/11/2026): daemoxcp_work, started by the root part, the work routes only.
        for (String a : args) if ("--work-part".equals(a)) { System.exit(WorkPartMain.runWorkPart()); return; }
        // The update from FreeBSD Web Panel's check, before anything changes (SitesBeforeUpdate): read only, nothing of
        // what follows (no folder made, no database opened, no log written).
        if (args.length > 0 && org.daemoxcp.web.system.SitesBeforeUpdate.FLAG.equals(args[0])) {
            System.exit(org.daemoxcp.web.system.SitesBeforeUpdate.cli(args, System.out));
            return;
        }

        // Logging: Java's defaults, as in DaemoxCP Mail. INFO and above go to the console, and the service sends
        // the console to panel.log. The root logger used to be at ALL, with a console handler at ALL: every FINE
        // and FINER line of the JDK (the HTTP server's exchanges, the X.509 checks) ran over the menu on the
        // terminal, about 270 lines at the first start (24/11/2026).

        // Opened from the wrong folder, or the menu without being root: said now, before a file is written (PanelFolder).
        int openedWrong = ConsoleCommands.openedWrong(args);
        if (openedWrong != 0) { System.exit(openedWrong); return; }

        sessionsManager = new WebSessions();
        String directoryPath = "./database/";
        try {
            createDirectoryIfNotExists(directoryPath);
        } catch (IOException e) {
            System.err.println("An error occurred: " + e.getMessage());
            e.printStackTrace();
        }
        directoryPath = "./install_scripts/";
        try {
            createDirectoryIfNotExists(directoryPath);
        } catch (IOException e) {
            System.err.println("An error occurred: " + e.getMessage());
            e.printStackTrace();
        }

        // The product name (DaemoxCP Web, 17/11/2026) on a machine installed earlier: the configuration
        // database in every process, before anyone opens it; the rest (data folder, service, jail)
        // only in the service or in the menu, as root.
        org.daemoxcp.web.system.ProductRename.configDatabase();
        if (org.daemoxcp.web.system.ProductRename.applies(args)) org.daemoxcp.web.system.ProductRename.atServiceStart();
        if ("root".equals(System.getProperty("user.name"))) org.daemoxcp.web.system.StateFolder.open();

        // A one-time access code, to log in without email or passkey (first login, lost
        // email). Only someone with a shell on the server generates it, from the panel folder:
        //   java -jar daemoxcp-web.jar --access-code [admin-name]
        // --lang xx is the console's language, not a name: --access-code --lang en must not take "--lang" for one.
        String[] commandArgs = org.daemoxcp.web.i18n.ConsoleLanguage.withoutFlag(args);
        for (int i = 0; i < commandArgs.length; i++) {
            if ("--access-code".equals(commandArgs[i])) {
                System.exit(ConsoleCommands.printAccessCode(i + 1 < commandArgs.length ? commandArgs[i + 1] : null, args));
            }
            // The panel's port only from Cloudflare, off (everyone) or on (cloudflare): see setPanelPort.
            if ("--panel-port".equals(commandArgs[i])) {
                System.exit(ConsoleCommands.setPanelPort(i + 1 < commandArgs.length ? commandArgs[i + 1] : null, args));
            }
            // The firewall rules the panel would write now, for who keeps a pf.conf of their own: see ConsoleCommands.pfRules.
            if ("--pf-rules".equals(commandArgs[i])) System.exit(ConsoleCommands.pfRules(args));
            // The installation the menu started, as a process of its own: see ServerSetup.
            if (ServerSetup.FLAG.equals(commandArgs[i])) System.exit(ServerSetup.job(args));
            // The installation looked at from beginning to end: see ConsoleCommands.check.
            if (org.daemoxcp.web.system.InstallCheck.FLAG.equals(commandArgs[i])) System.exit(ConsoleCommands.check(args));
            // The MySQL set aside by the menu's maintenance, put back: see ConsoleCommands.mysqlBack.
            if (org.daemoxcp.web.system.MysqlReinstall.FLAG.equals(commandArgs[i])) System.exit(ConsoleCommands.mysqlBack(i + 1 < commandArgs.length ? commandArgs[i + 1] : null, args));
            // The family the sites and the panel accept: the way back when a choice shut someone out (see setIpFamily).
            if ("--ip-family".equals(commandArgs[i])) {
                System.exit(ConsoleCommands.setIpFamily(i + 1 < commandArgs.length ? commandArgs[i + 1] : null, args));
            }
        }

        // Web-only mode: no menu on screen.
        //
        // It is needed so that the panel can be started from rc.d ("service daemoxcp_web start"),
        // where there is no terminal at all. Lanterna demands one: without this mode
        // createScreen() fails, the process dies an instant after starting and the
        // panel stays off without anyone knowing.
        // The web server never needed the terminal: it only writes to System.out.
        boolean webOnly = false;
        for (String a1 : args) if ("--web".equals(a1)) webOnly = true;
        if (webOnly) {
            // --web is the service: no key to press, whatever the terminal says.
            nonInteractive = true;
            System.out.println("Starting in web-only mode: no on-screen menu.");
            System.out.println("The menu can be opened beside it: the same line without --web, as root, in a terminal.");

            RootPartStart.startCommon();
            ConsoleCommands.warnIfNoLogin();

            // If the server does not start the process must exit non-zero: with exit 0
            // "service daemoxcp_web start" succeeds and the panel stays off without anyone knowing.
            System.exit(RootPartStart.startWebServer() ? 0 : 1);
            return;
        }

        ConsoleCommands.menu(args);
    }
}