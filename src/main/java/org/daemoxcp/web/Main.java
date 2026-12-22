package org.daemoxcp.web;

import com.googlecode.lanterna.TextColor;
import com.googlecode.lanterna.TerminalSize;
import com.googlecode.lanterna.gui2.*;
import com.googlecode.lanterna.screen.Screen;
import com.googlecode.lanterna.terminal.DefaultTerminalFactory;
import org.daemoxcp.web.scripts.*;
import org.daemoxcp.web.db.DatabaseManager;
import org.daemoxcp.web.gui.Welcome;
import org.daemoxcp.web.gui.ModifyData;
import org.daemoxcp.web.gui.Chooser;
import org.daemoxcp.web.i18n.I18n;
import com.googlecode.lanterna.gui2.dialogs.MessageDialogButton;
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

    /** As in the mail panel: an already written value to confirm, Enter in the field counts as OK, Cancel is the first button. */
    public static String showTextInputDialogWithDefault(MultiWindowTextGUI gui, String title, String description, String defaultValue) {
        final String[] result = {null};

        BasicWindow window = new BasicWindow(title);
        Panel panel = new Panel();
        panel.setLayoutManager(new GridLayout(2));

        if (description != null && !description.isEmpty()) {
            panel.addComponent(new Label(description));
            panel.addComponent(new EmptySpace());
        }

        // Enter in the field counts as OK. In Lanterna, Enter in a one-line field moves the focus to the next component,
        // which here is Cancel: whoever typed the value and pressed Enter twice, as one does in any form, cancelled
        // what they had typed (the same defect found in the mail panel on 20/11/2026).
        TextBox textBox = new TextBox(new TerminalSize(40, 1)) {
            @Override
            public Result handleKeyStroke(com.googlecode.lanterna.input.KeyStroke key) {
                if (key.getKeyType() == com.googlecode.lanterna.input.KeyType.Enter) {
                    result[0] = getText();
                    window.close();
                    return Result.HANDLED;
                }
                return super.handleKeyStroke(key);
            }
        };
        if (defaultValue != null && !defaultValue.isEmpty()) {
            textBox.setText(defaultValue);
        }
        panel.addComponent(new Label(org.daemoxcp.web.i18n.I18n.tr("console.input")));
        panel.addComponent(textBox);

        // Cancel first: it is the one that has the focus after the field
        panel.addComponent(new Button(org.daemoxcp.web.i18n.I18n.tr("console.cancel"), () -> {
            result[0] = null;
            window.close();
        }));
        panel.addComponent(new Button(org.daemoxcp.web.i18n.I18n.tr("console.ok"), () -> {
            result[0] = textBox.getText();
            window.close();
        }));

        window.setComponent(panel);
        gui.addWindowAndWait(window);

        return result[0];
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
    private static final String ANSI_BLUE = COLOURS ? "\u001B[34m" : "";
    private static final String ANSI_CYAN = COLOURS ? "\u001B[36m" : "";
    /** MySQL's rc script: there only once the MySQL package is installed. */
    private static final String MYSQL_RC_SCRIPT = "/usr/local/etc/rc.d/mysql-server";

    /**
     * Execute a shell script with detailed output
     * @param scriptPath Path to the script
     * @param scriptName Name for display
     * @param args Arguments to pass to the script
     * @return true if script succeeded (exit code 0), false otherwise
     */
    public static boolean executeScript(String scriptPath, String scriptName, String... args) {
        return executeScript(scriptPath, scriptName, java.util.Map.of(), true, args);
    }

    /**
     * Like {@link #executeScript}, without the pause at its end: the first step of a menu option that does more after the
     * script (PHP's jail after nginx, MySQL's socket into the jails, Kafka's access), which pauses once, after the last of
     * its outcomes ({@link #waitForEnter}). Until 12/12/2026 the script's own pause came first, then the rest ran and the
     * menu came back at once: what it said (PHP ready in its jail, or why not) was gone before anyone could read it, and
     * "Press ENTER" stood under a "completed" said before PHP's jail was even started.
     */
    static boolean executeScriptFirst(String scriptPath, String scriptName) {
        return executeScript(scriptPath, scriptName, java.util.Map.of(), false);
    }

    /**
     * Like {@link #executeScript}, with secrets for the script in its environment (name, value): never among its
     * arguments, never printed.
     *
     * <p>It is needed for the MySQL installation and its root password. Until 29/11/2026 the password was the script's
     * first argument: ps showed it to every user of the server while the script ran (FreeBSD's default, before the
     * panel turned see_other_uids off), and before that the "Arguments: ..." line wrote it in clear text on standard
     * output, which, when started by the service, is a file ({@code /var/db/daemoxcp-web/panel.log}). The environment
     * of another user's process is not readable on FreeBSD (procstat -e refused, measured on the VM); the script takes
     * the value and unsets the variable at once (MysqlScript).
     */
    public static boolean executeScriptWithSecrets(String scriptPath, String scriptName, java.util.Map<String, String> secrets) {
        return executeScript(scriptPath, scriptName, secrets, true);
    }

    /** Like {@link #executeScriptWithSecrets}, without the pause at its end, as {@link #executeScriptFirst}. */
    static boolean executeScriptWithSecretsFirst(String scriptPath, String scriptName, java.util.Map<String, String> secrets) {
        return executeScript(scriptPath, scriptName, secrets, false);
    }

    private static boolean executeScript(String scriptPath, String scriptName, java.util.Map<String, String> secrets, boolean pause, String... args) {
        System.out.println();
        System.out.println(ANSI_CYAN + "═══════════════════════════════════════════════════════════════" + ANSI_RESET);
        System.out.println(ANSI_CYAN + I18n.tr("console.run.executing", java.util.Map.of("name", scriptName)) + ANSI_RESET);
        System.out.println(ANSI_CYAN + I18n.tr("console.run.script", java.util.Map.of("path", scriptPath)) + ANSI_RESET);
        if (args.length > 0) {
            System.out.println(ANSI_CYAN + I18n.tr("console.run.arguments", java.util.Map.of("args", String.join(" ", args))) + ANSI_RESET);
        }
        if (!secrets.isEmpty()) {
            System.out.println(ANSI_CYAN + I18n.tr("console.run.secretsHidden", java.util.Map.of("n", String.valueOf(secrets.size()))) + ANSI_RESET);
        }
        System.out.println(ANSI_CYAN + "═══════════════════════════════════════════════════════════════" + ANSI_RESET);
        System.out.println();

        // Check if script exists
        File scriptFile = new File(scriptPath);
        if (!scriptFile.exists()) {
            System.out.println(ANSI_RED + I18n.tr("console.run.notFound", java.util.Map.of("path", scriptPath)) + ANSI_RESET);
            System.out.println(ANSI_YELLOW + I18n.tr("console.run.directory", java.util.Map.of("dir", System.getProperty("user.dir"))) + ANSI_RESET);
            if (pause) waitForEnter();
            return false;
        }

        if (!scriptFile.canExecute()) {
            System.out.println(ANSI_YELLOW + I18n.tr("console.run.notExecutable") + ANSI_RESET);
            scriptFile.setExecutable(true);
        }

        try {
            // Build command with arguments
            String[] command = new String[2 + args.length];
            command[0] = "sh";
            command[1] = scriptPath;
            System.arraycopy(args, 0, command, 2, args.length);

            ProcessBuilder processBuilder = new ProcessBuilder(command);
            processBuilder.environment().putAll(secrets);
            processBuilder.redirectErrorStream(true);
            // The child's stdin is /dev/null, always. The default of ProcessBuilder
            // is a pipe whose write end the JVM keeps open and never
            // writes to: a script that reads gets neither data nor EOF, and
            // stays stuck forever. Measured on the VM: a script with "read x" hangs
            // executeScript in all three conditions -- panel stdin on an open
            // pipe, on /dev/null, and on a real pty with ENTER ready. So it is not
            // a fault of non-interactivity alone: that pipe is of no use to anyone, because
            // not even an operator at the terminal can answer (what they type goes to the
            // panel's stdin, which waitForEnter() reads, not to the script). That is why
            // it is not conditioned on nonInteractive.
            // With /dev/null the read returns EOF: the script no longer stops and its exit
            // code reaches the caller. Beware, whoever adds a script that reads:
            // EOF is not an error, so "read x" continues with an EMPTY value. Whoever reads
            // must check the result of the read, otherwise it goes on with nothing.
            processBuilder.redirectInput(ProcessBuilder.Redirect.from(new File("/dev/null")));
            processBuilder.directory(new File(System.getProperty("user.dir")));

            Process process = org.daemoxcp.web.util.Shell.start(processBuilder);

            // Read and display output in real-time
            StringBuilder fullOutput = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    System.out.println(line);
                    fullOutput.append(line).append("\n");
                }
            }

            int exitCode = process.waitFor();

            System.out.println();
            System.out.println("═══════════════════════════════════════════════════════════════");

            if (exitCode == 0) {
                System.out.println(ANSI_GREEN + I18n.tr("console.run.success", java.util.Map.of("name", scriptName)) + ANSI_RESET);
                System.out.println(ANSI_GREEN + I18n.tr("console.run.exitCode", java.util.Map.of("code", String.valueOf(exitCode))) + ANSI_RESET);
            } else {
                System.out.println(ANSI_RED + I18n.tr("console.run.failed", java.util.Map.of("name", scriptName)) + ANSI_RESET);
                System.out.println(ANSI_RED + I18n.tr("console.run.exitCode", java.util.Map.of("code", String.valueOf(exitCode))) + ANSI_RESET);
                System.out.println();
                System.out.println(ANSI_YELLOW + I18n.tr("console.run.checkOutput") + ANSI_RESET);
            }

            System.out.println("═══════════════════════════════════════════════════════════════");
            System.out.println();

            if (pause) waitForEnter();
            return exitCode == 0;

        } catch (IOException e) {
            System.out.println(ANSI_RED + I18n.tr("console.run.error", java.util.Map.of("error", String.valueOf(e.getMessage()))) + ANSI_RESET);
            e.printStackTrace();
            if (pause) waitForEnter();
            return false;
        } catch (InterruptedException e) {
            System.out.println(ANSI_RED + I18n.tr("console.run.interrupted", java.util.Map.of("error", String.valueOf(e.getMessage()))) + ANSI_RESET);
            Thread.currentThread().interrupt();
            if (pause) waitForEnter();
            return false;
        }
    }

    /**
     * True when there is nobody who can press a key: started from rc.d, from cron, from a
     * runner, or an `ssh host 'java ...'` without -t.
     *
     * It is class state and not a parameter because it used to be a parameter: it reached
     * one function only and all the other waits stayed uncovered, executeScript() included,
     * the one that kept a process stuck for seven hours and fifty minutes after a successful
     * installation. Here waitForEnter() and startWebServer() read it: they are all the points
     * where the process stops to wait for a person.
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

    /**
     * Stops until someone presses ENTER. Without a terminal it does not stop and prints
     * nothing: the message assumes a reader who is not there, and the wait never ends.
     * With stdin closed System.in.read() reads EOF and the process rushes on; with stdin
     * on an open pipe -- ssh without -t, cron, a runner -- it reads nothing and stays stuck
     * forever. It is the second form that kept a successful installation stuck for seven
     * hours and fifty minutes: process alive, exit code 0, no error anywhere.
     */
    static void waitForEnter() {
        if (nonInteractive) return;
        System.out.println(ANSI_YELLOW + I18n.tr("console.pressEnter") + ANSI_RESET);
        try {
            System.in.read();
            // Clear any remaining input
            while (System.in.available() > 0) {
                System.in.read();
            }
        } catch (IOException e) {
            // Ignore
        }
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
            System.out.println("To see the menu again: stop this process and start it without --web.");

            RootPartStart.startCommon();
            ConsoleCommands.warnIfNoLogin();

            // If the server does not start the process must exit non-zero: with exit 0
            // "service daemoxcp_web start" succeeds and the panel stays off without anyone knowing.
            System.exit(RootPartStart.startWebServer() ? 0 : 1);
            return;
        }

        // Everything the start does, before the menu draws the screen: what it prints (a MySQL restart, a pf
        // change) stays on the terminal above the menu instead of being drawn over it.
        boolean databaseCreated = RootPartStart.startCommon();
        ConsoleCommands.chooseConsoleLanguage(args);

        Screen screen = null;
        try {
            screen = new DefaultTerminalFactory().createScreen();
            screen.startScreen();
        } catch (IOException e) {
            throw new RuntimeException(e);
        }

        MultiWindowTextGUI gui = new MultiWindowTextGUI(screen, new DefaultWindowManager(), new EmptySpace(TextColor.ANSI.BLUE));
        Welcome simpleBox = new Welcome(I18n.tr("console.infoTitle"),
                I18n.tr("console.welcome", java.util.Map.of("name", org.daemoxcp.web.system.Product.NAME)));
        simpleBox.show(gui);
        if (databaseCreated) new Welcome(I18n.tr("console.infoTitle"), I18n.tr("console.dbReady")).show(gui);

        if (!dbManager.configMissing()) {
            while (true) {
                Chooser chooser = new Chooser();
                try {
                    chooser.run(gui);
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
                switch(chooser.option){
                    case 0:
                        System.exit(0);
                        break;
                    case 1:
                        ModifyData data = new ModifyData(dbManager);
                        try {
                            data.show(gui);
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                        break;
                    case 2:
                        // Install MySQL - ask for confirmation first
                        // No first: it is the button already selected, so Enter says no. Before, Yes was first, and
                        // one Enter too many reinstalled MySQL and deleted every database (24/11/2026).
                        Welcome mysqlConfirm = new Welcome(I18n.tr("console.installTitle"), I18n.tr("console.mysqlInstallConfirm"),
                            MessageDialogButton.No, MessageDialogButton.Yes);
                        MessageDialogButton mysqlResult = mysqlConfirm.show(gui);
                        if (mysqlResult != MessageDialogButton.Yes) {
                            break;
                        }

                        // The first password is not configured: it is generated. Before, here, a
                        // freshly installed panel stopped with "MySQL password must not
                        // be empty. Configure it first", that is, it asked a person to
                        // make up the secret that protects the database.
                        String mysqlPassword;
                        try {
                            boolean hadPassword = !org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword().isEmpty();
                            mysqlPassword = org.daemoxcp.web.security.PanelSecrets.ensureMysqlRootPassword();
                            if (mysqlPassword.isEmpty()) {
                                new Welcome(I18n.tr("console.errorTitle"), I18n.tr("console.mysql.secretNotSaved")).show(gui);
                                break;
                            }
                            if (!hadPassword)
                                new Welcome(I18n.tr("console.infoTitle"), I18n.tr("console.mysql.generated", java.util.Map.of("n", String.valueOf(mysqlPassword.length())))).show(gui);
                        } catch (Exception ex) {
                            new Welcome(I18n.tr("console.errorTitle"), I18n.tr("console.mysql.secretsError", java.util.Map.of("error", String.valueOf(ex.getMessage())))).show(gui);
                            break;
                        }
                        try {
                            screen.stopScreen();
                        } catch (IOException e) {
                            throw new RuntimeException(e);
                        }
                        // The TLS settings and the certificates of the MySQL of before set aside first, renamed, nothing
                        // deleted: they belong to a CA and to users that go with the data (MysqlReinstall). If that
                        // fails, nothing is stopped or emptied.
                        try {
                            java.util.List<String> aside = org.daemoxcp.web.system.MysqlReinstall.setAside();
                            if (!aside.isEmpty()) {
                                System.out.println("\n" + I18n.tr("console.mysql.aside"));
                                for (String line : aside) System.out.println("  | " + line);
                            }
                        } catch (IOException ex) {
                            System.out.println("\n" + I18n.tr("console.mysql.asideNot", java.util.Map.of("kind", ex.getClass().getSimpleName())));
                            // What stopped it, as Java said it (root's own console: a path is no secret here)
                            System.out.println("  | " + ex.getMessage());
                            waitForEnter();
                            try {
                                screen.startScreen();
                            } catch (IOException e) {
                                throw new RuntimeException(e);
                            }
                            break;
                        }
                        // Stop MySQL and clean data directory for fresh install
                        System.out.println("\n" + I18n.tr("console.mysql.stopping"));
                        // What each command wrote shown after it, and its outcome said as it is: until 18/12/2026 they
                        // had no time limit, and the folder was "emptied" whatever rm answered. A MySQL not installed
                        // yet, or not running, has nothing to stop: until 22/12/2026 the first installation of a new
                        // server, as the README goes, showed rc's "mysql-server does not exist" and a WARNING.
                        if (!new File(MYSQL_RC_SCRIPT).canExecute()) {
                            System.out.println(I18n.tr("console.mysql.notInstalledYet"));
                        } else if (!org.daemoxcp.web.util.Shell.run(java.time.Duration.ofMinutes(1),
                                "service", "mysql-server", "onestatus").success()) {
                            System.out.println(I18n.tr("console.mysql.notRunning"));
                        } else {
                            // onestop: it stops whatever mysql_enable says
                            org.daemoxcp.web.util.Shell.Result stopped = org.daemoxcp.web.util.Shell.run(
                                    java.time.Duration.ofMinutes(10), "service", "mysql-server", "onestop");
                            if (!stopped.outputTrim().isEmpty()) System.out.println(stopped.outputTrim());
                            if (!stopped.success())
                                System.out.println(I18n.tr("console.mysql.notStopped", java.util.Map.of("error",
                                        stopped.timedOut() ? "timeout" : "exit " + stopped.exitCode())));
                        }
                        System.out.println(I18n.tr("console.mysql.cleaning"));
                        org.daemoxcp.web.util.Shell.Result removed = org.daemoxcp.web.util.Shell.run(
                                java.time.Duration.ofMinutes(30), "rm", "-rf", "/var/db/mysql");
                        if (!removed.outputTrim().isEmpty()) System.out.println(removed.outputTrim());
                        System.out.println(removed.success() ? I18n.tr("console.mysql.cleaned")
                                : I18n.tr("console.mysql.notCleaned", java.util.Map.of("error",
                                        removed.timedOut() ? "timeout" : "exit " + removed.exitCode())));
                        // Clear MySQL users from SQLite (they no longer exist in MySQL)
                        System.out.println(I18n.tr("console.mysql.clearingUsers"));
                        dbManager.clearAllMysqlUsers();
                        if (executeScriptWithSecretsFirst("./install_scripts/install_mysql.sh", I18n.tr("console.job.mysql"),
                                java.util.Map.of(org.daemoxcp.web.scripts.MysqlScript.ROOT_PASSWORD_VARIABLE, mysqlPassword))) {
                            dbManager.setServiceInstalled("mysql", true);
                            // Sites already in the PHP jails (PHP-JAILS.md stage 7): MySQL's socket reaches them.
                            String sockWhy = org.daemoxcp.web.system.SitePhp.mysqlToJails(line -> System.out.println("  | " + line));
                            if (sockWhy != null) System.out.println(I18n.tr("console.mysql.jailsNot", java.util.Map.of("why", sockWhy)));
                        }
                        waitForEnter();
                        try {
                            screen.startScreen();
                        } catch (IOException e) {
                            throw new RuntimeException(e);
                        }
                        break;
                    case 3:
                        // Install NGINX + PHP - ask for confirmation first
                        Welcome nginxConfirm = new Welcome(I18n.tr("console.installTitle"), I18n.tr("console.nginxInstallConfirm"),
                            MessageDialogButton.No, MessageDialogButton.Yes);
                        MessageDialogButton nginxResult = nginxConfirm.show(gui);
                        if (nginxResult != MessageDialogButton.Yes) {
                            break;
                        }

                        try {
                            screen.stopScreen();
                        } catch (IOException e) {
                            throw new RuntimeException(e);
                        }
                        if (executeScriptFirst("./install_scripts/install_nginx_php.sh", I18n.tr("console.job.nginx"))) {
                            dbManager.setServiceInstalled("nginx", true);
                            // PHP in the default version's jail, never on the server (PHP-JAILS.md stage 7).
                            System.out.println("\n" + I18n.tr("console.php.jail"));
                            String phpWhy = org.daemoxcp.web.system.SitesToJails.fresh(line -> System.out.println("  | " + line));
                            if (phpWhy == null) dbManager.setServiceInstalled("php", true);
                            System.out.println(phpWhy == null ? I18n.tr("console.php.jailDone") : I18n.tr("console.php.jailNot", java.util.Map.of("why", phpWhy)));
                            // The sites apart from the first moment: the shared OPcache closed, nginx's logs root's.
                            org.daemoxcp.web.system.PhpIsolation.ensureAtBoot();
                            org.daemoxcp.web.system.NginxRealIp.ensureAtBoot();
                            org.daemoxcp.web.system.DefaultTlsServer.ensureAtBoot();
                            org.daemoxcp.web.system.ServiceLogs.ensureAtBoot();
                            // Opening a public port with nothing that stops whoever tries
                            // credentials in bursts is not a finished installation: the
                            // guard goes in here, not "later".
                            System.out.println("\n" + I18n.tr("console.f2b.setting"));
                            org.json.JSONObject f2b = org.daemoxcp.web.system.Fail2ban.install(true);
                            System.out.println(f2b.optBoolean("success")
                                    ? I18n.tr("console.f2b.done")
                                    : I18n.tr("console.f2b.warning", java.util.Map.of("error", f2b.optString("error"))));
                            System.out.println(f2b.optJSONArray("steps"));
                        }
                        waitForEnter();
                        try {
                            screen.startScreen();
                        } catch (IOException e) {
                            throw new RuntimeException(e);
                        }
                        break;
                    case 4:
                        try {
                            screen.stopScreen();
                            RootPartStart.startWebServer();
                            screen.startScreen();
                        } catch(Exception ex){
                            ex.printStackTrace();
                            try {
                                screen.startScreen();
                            } catch (IOException ignored) {}
                        }
                        break;
                    case 5:
                        ConsoleCommands.changeRootPassword(dbManager, gui);
                        break;
                    case 8:
                        // The emergency access code
                        ConsoleCommands.emergencyAccess(gui);
                        break;
                    case 6: {
                        // Time zone, NTP and DNS. The time zone is chosen by whoever installs, as in the mail panel:
                        // before it was always Europe/Rome. The one the system already has is proposed, and a wrong
                        // name does not go on.
                        String zone = showTextInputDialogWithDefault(gui, org.daemoxcp.web.i18n.I18n.tr("console.tz.title"),
                                org.daemoxcp.web.i18n.I18n.tr("console.tz.ask"),
                                org.daemoxcp.web.system.SystemTimeZone.current());
                        // Checked as typed: a name with a space at its edge is refused, never trimmed (rule r4).
                        if (zone == null) break;
                        String zoneProblem = org.daemoxcp.web.system.SystemTimeZone.problem(zone);
                        if (zoneProblem != null) {
                            new Welcome(org.daemoxcp.web.i18n.I18n.tr("console.tz.title"), zoneProblem, MessageDialogButton.OK).show(gui);
                            break;
                        }
                        try {
                            screen.stopScreen();
                        } catch (IOException e) {
                            throw new RuntimeException(e);
                        }
                        executeScript("./install_scripts/setup_timezone_and_dns.sh", I18n.tr("console.job.timezone"), zone);
                        try {
                            screen.startScreen();
                        } catch (IOException e) {
                            throw new RuntimeException(e);
                        }
                        break;
                    }
                    case 7:
                        // Kafka (KRaft) + Debezium installation
                        try {
                            screen.stopScreen();
                        } catch (IOException e) {
                            throw new RuntimeException(e);
                        }
                        if (executeScriptFirst("./install_scripts/install_kafka.sh", I18n.tr("console.job.kafka"))) {
                            dbManager.setServiceInstalled("kafka", true);
                            // Only the panel and Kafka Connect get into Kafka (KafkaAuth), from the first minute.
                            try {
                                System.out.println(I18n.tr(org.daemoxcp.web.system.KafkaAuth.ensure() ? "server.kafka.auth.on" : "server.kafka.auth.notOn"));
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                        }
                        waitForEnter();
                        try {
                            screen.startScreen();
                        } catch (IOException e) {
                            throw new RuntimeException(e);
                        }
                        break;
                    default:
                        continue;
                }
            }
        }
        try {
            screen.stopScreen();
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }
}