package org.daemoxcp.web;

import com.googlecode.lanterna.gui2.*;
import com.googlecode.lanterna.gui2.dialogs.MessageDialogButton;
import java.sql.ResultSet;
import org.daemoxcp.web.gui.Welcome;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.db.DatabaseManager;

/**
 * What the server's terminal does without the web: the one-time access code, the address family, the panel's port
 * from Cloudflare or everyone, the console's language, the emergency access and MySQL's root password from the
 * menu.
 *
 * <p>Split out of {@link Main} (CLASS-SPLIT.md, stage 4).
 */
final class ConsoleCommands {

    private ConsoleCommands() {}


    /** The console's language: the on-screen menu and the command-line commands (ConsoleLanguage). */
    static String consoleLanguage = "en";
    /** True if the language comes from --lang or from the terminal: then a command for an administrator does not change it. */
    static boolean consoleLanguageAsked = false;

    public static String showTextInputDialog(MultiWindowTextGUI gui, String title, String description) {
        return Main.showTextInputDialogWithDefault(gui, title, description, "");
    }

    /** Generates and prints an access code from the console; returns the process exit code. */
    static int printAccessCode(String username, String[] args) {
        Main.dbManager = new DatabaseManager();
        if (Main.dbManager.configMissing()) { Main.dbManager.create_tables(); Main.dbManager.insert_data_default(); }
        Main.dbManager.ensureAuthTablesExist();
        org.daemoxcp.web.security.AuthStore.migrate();
        chooseConsoleLanguage(args);
        useAdminLanguage(username);
        ConsoleResult r = accessCode(username);
        (r.ok() ? System.out : System.err).println(r.text());
        return r.ok() ? 0 : 2;
    }

    /**
     * The family the sites, the panel and an open MySQL accept, from the server's terminal (26/11/2026): the way back
     * when a choice made on the Settings page shut someone out. SSH is never part of it, so this always works. As
     * root, from the panel's folder, with the service running or not: pf is written again at once.
     *   java -jar daemoxcp-web.jar --ip-family both|ipv4|ipv6
     */
    static int setIpFamily(String value, String[] args) {
        Main.dbManager = new DatabaseManager();
        if (Main.dbManager.configMissing()) { Main.dbManager.create_tables(); Main.dbManager.insert_data_default(); }
        chooseConsoleLanguage(args);
        org.daemoxcp.web.system.IpFamily.Family f = org.daemoxcp.web.system.IpFamily.Family.of(value);
        if (f == null) {
            System.err.println(I18n.tr("console.ipFamily.usage"));
            return 64;
        }
        if (!"root".equals(System.getProperty("user.name"))) {
            System.err.println(I18n.tr("console.panelPort.root"));
            return 77;
        }
        // From the terminal: confirmed (whoever types it has read the README), and no connection of the page to protect.
        org.daemoxcp.web.system.IpFamily.Outcome o = org.daemoxcp.web.system.IpFamily.choose(f, true, null);
        if (!o.done()) {
            System.err.println(o.error());
            return 2;
        }
        for (String w : o.warnings()) System.out.println("- " + w);
        System.out.println(I18n.tr("console.ipFamily.done." + f.key));
        return 0;
    }

    /** The check's lines fit in any terminal. */
    static final int CHECK_WIDTH = 78;

    /**
     * The program opened from the wrong folder, or the menu by a user who is not root: said, with what to write. 0 when it
     * may start, otherwise the exit. Before anything is written, so the language is the terminal's or --lang's.
     */
    static int openedWrong(String[] args) {
        org.daemoxcp.web.system.PanelFolder.Refusal r = org.daemoxcp.web.system.PanelFolder.refusal(
                java.util.List.of(org.daemoxcp.web.i18n.ConsoleLanguage.withoutFlag(args)));
        if (r == null) return 0;
        java.util.List<String> languages = org.daemoxcp.web.i18n.I18n.LANGUAGES;
        org.daemoxcp.web.i18n.I18n.setCurrent(org.daemoxcp.web.i18n.ConsoleLanguage.choose(
                org.daemoxcp.web.i18n.ConsoleLanguage.fromFlag(args, languages, v -> { }),
                org.daemoxcp.web.i18n.ConsoleLanguage.fromTerminal(System.getenv(), languages), null, null));
        System.err.println(org.daemoxcp.web.i18n.I18n.tr(r.key(), r.values()));
        return r.exit();
    }

    /**
     * The installation looked at from beginning to end, from the server's terminal: where it is needed when the panel
     * does not open (InstallCheck). As root, from the panel's folder, with the service running or not; it changes
     * nothing. 0 when nothing is wrong, 1 when something is.
     *   java -jar daemoxcp-web.jar --check
     */
    static int check(String[] args) {
        Main.dbManager = new DatabaseManager();
        if (Main.dbManager.configMissing()) { Main.dbManager.create_tables(); Main.dbManager.insert_data_default(); }
        chooseConsoleLanguage(args);
        if (!"root".equals(System.getProperty("user.name"))) {
            System.err.println(I18n.tr("console.check.asRoot"));
            return 77;
        }
        Main.dbManager.ensureAuthTablesExist();
        org.daemoxcp.web.security.AuthStore.migrate();
        return org.daemoxcp.web.system.InstallCheck.console(System.out, CHECK_WIDTH);
    }

    /** Option 4's question: MySQL already here with its databases, which are set aside, or not. */
    static String mysqlQuestion() {
        java.util.List<String> databases;
        try {
            databases = org.daemoxcp.web.system.MysqlReinstall.databases();
        } catch (java.io.IOException e) {
            return I18n.tr("console.mysqlInstallConfirm");
        }
        if (databases.isEmpty()) return I18n.tr("console.mysqlInstallConfirm");
        StringBuilder names = new StringBuilder();
        for (String d : databases.subList(0, Math.min(6, databases.size()))) names.append("  ").append(d).append('\n');
        if (databases.size() > 6) names.append("  ").append(I18n.tr("console.mysqlAgain.more", java.util.Map.of("n", String.valueOf(databases.size() - 6)))).append('\n');
        return I18n.trn("console.mysqlAgainConfirm", databases.size(), java.util.Map.of("names", names.toString()));
    }

    /**
     * A MySQL that the menu's option 4 set aside, put back with its databases, users, settings and certificates; the one
     * of now set aside in its turn. Without a name: those there are, with what to write. As root, from the panel's folder,
     * with the service running or not. If it does not work everything is as it was.
     *   java -jar daemoxcp-web.jar --mysql-back [before-reinstall-20261223T171501Z]
     */
    static int mysqlBack(String name, String[] args) {
        Main.dbManager = new DatabaseManager();
        if (Main.dbManager.configMissing()) { Main.dbManager.create_tables(); Main.dbManager.insert_data_default(); }
        chooseConsoleLanguage(args);
        if (!"root".equals(System.getProperty("user.name"))) {
            System.err.println(I18n.tr("console.mysqlBack.root"));
            return 77;
        }
        try {
            java.util.List<org.daemoxcp.web.system.MysqlReinstall.Aside> there = org.daemoxcp.web.system.MysqlReinstall.available();
            if (there.isEmpty()) {
                System.out.println(I18n.tr("console.mysqlBack.none"));
                return name == null ? 0 : 2;
            }
            if (name == null || there.stream().noneMatch(a -> a.suffix().equals("." + name))) {
                (name == null ? System.out : System.err).println(I18n.tr(name == null ? "console.mysqlBack.list" : "console.mysqlBack.unknown"));
                for (org.daemoxcp.web.system.MysqlReinstall.Aside a : there) {
                    System.out.println();
                    System.out.println(a.databases().isEmpty() ? I18n.tr("console.mysqlBack.empty") : String.join(", ", a.databases()));
                    System.out.println("  " + org.daemoxcp.web.system.MysqlReinstall.command(a.suffix()));
                }
                return name == null ? 0 : 64;
            }
        } catch (java.io.IOException e) {
            System.err.println(e);
            return 2;
        }
        // The log lines in the menu's file: on the terminal, only the sentences for who is in front of it.
        org.daemoxcp.web.util.MenuLog.start(java.nio.file.Path.of(org.daemoxcp.web.system.RcService.DATA_DIR, "menu.log"));
        String why = org.daemoxcp.web.system.MysqlReinstall.putBack("." + name, System.out::println);
        if (why != null) {
            System.err.println(I18n.tr("console.mysqlBack.not", java.util.Map.of("why", why)));
            return 2;
        }
        Main.dbManager.setServiceInstalled("mysql", true);
        String jails = org.daemoxcp.web.system.SitePhp.mysqlToJails(line -> System.out.println("  | " + line));
        if (jails != null) System.out.println(I18n.tr("console.mysql.jailsNot", java.util.Map.of("why", jails)));
        System.out.println(I18n.tr("console.mysqlBack.done"));
        return 0;
    }

    /** Whoever installs has read that the panel does not update a base system made of packages, and goes on. */
    private static boolean packagedBaseAccepted;

    /** Cancel is the button already selected: Enter does not go on. */
    private static boolean goOnAllTheSame(MultiWindowTextGUI gui, String text) {
        return new Welcome(I18n.tr("console.install.beforeTitle"), text, com.googlecode.lanterna.gui2.dialogs.MessageDialogButton.Cancel,
                com.googlecode.lanterna.gui2.dialogs.MessageDialogButton.OK).show(gui) == com.googlecode.lanterna.gui2.dialogs.MessageDialogButton.OK;
    }

    /**
     * Before an installation from the menu touches anything: what would stop it halfway (no network, no space, no ZFS
     * for PHP's jail), said with what to do. False when it must not start.
     */
    static boolean mayInstall(MultiWindowTextGUI gui, boolean jail) {
        BasicWindow w = new BasicWindow(I18n.tr("console.installTitle"));
        w.setComponent(new Label(I18n.tr("console.stop.looking")));
        w.setHints(java.util.List.of(Window.Hint.CENTERED));
        gui.addWindow(w);
        java.util.List<String> stops;
        String packagedBase;
        try {
            gui.updateScreen();
            stops = org.daemoxcp.web.system.InstallCheck.beforeInstalling(jail);
            packagedBase = stops.isEmpty() && !packagedBaseAccepted ? org.daemoxcp.web.system.InstallCheck.packagedBaseWarning() : null;
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        } finally {
            w.close();
        }
        if (stops.isEmpty()) {
            if (packagedBase == null) return true;
            // It works, but not FreeBSD's updates: now, with nothing on the server, it is easy to change. Asked once.
            packagedBaseAccepted = goOnAllTheSame(gui, packagedBase + I18n.tr("console.stop.packagedBase"));
            return packagedBaseAccepted;
        }
        new Welcome(I18n.tr("console.stop.title"), I18n.tr("console.stop.text") + "\n\n- " + String.join("\n\n- ", stops)).show(gui);
        return false;
    }

    /**
     * The panel's port only from Cloudflare, off or on again from the server's terminal (26/11/2026): to get into the
     * panel when Cloudflare is in the way (a name that changed, a proxy that is down), set things right from the
     * panel, then turn it on again. As root, from the panel's folder, with the service running or not: pf is written
     * again at once.
     *   java -jar daemoxcp-web.jar --panel-port everyone|cloudflare
     */
    static int setPanelPort(String value, String[] args) {
        Main.dbManager = new DatabaseManager();
        if (Main.dbManager.configMissing()) { Main.dbManager.create_tables(); Main.dbManager.insert_data_default(); }
        chooseConsoleLanguage(args);
        boolean everyone = org.daemoxcp.web.security.PfPolicy.FROM_EVERYONE.equals(value);
        if (!everyone && !org.daemoxcp.web.security.PfPolicy.FROM_CLOUDFLARE.equals(value)) {
            System.err.println(I18n.tr("console.panelPort.usage"));
            return 64;
        }
        if (!"root".equals(System.getProperty("user.name"))) {
            System.err.println(I18n.tr("console.panelPort.root"));
            return 77;
        }
        org.json.JSONObject r = org.daemoxcp.web.security.PfPolicy.setPanelFrom(value);
        if (!r.optBoolean("success")) {
            System.err.println(r.optString("error"));
            return 2;
        }
        java.util.Map<String, String> v = java.util.Map.of("port", String.valueOf(r.optInt("port")), "name", r.optString("name"));
        String key = everyone ? (r.optBoolean("cloudflareOnly") ? "console.panelPort.notWritten" : "console.panelPort.everyone")
                : r.optBoolean("cloudflareOnly") ? "console.panelPort.cloudflare"
                : !r.optBoolean("resolved", true) ? "console.panelPort.unresolved"
                : !r.optBoolean("viaCloudflare") ? "console.panelPort.notViaCloudflare" : "console.panelPort.notWritten";
        System.out.println(I18n.tr(key, v));
        return key.endsWith("notWritten") ? 3 : 0;
    }

    /**
     * The console language, in ConsoleLanguage's order, as in DaemoxCP Mail: --lang xx, the terminal's language
     * (LC_ALL, LC_MESSAGES, LANG), the panel's language (of the first administrator who chose one), English. It
     * becomes the process language (I18n), so every console text follows it. Before, the console mixed English
     * windows written in the code with Italian ones from the language files (24/11/2026).
     */
    static void chooseConsoleLanguage(String[] args) {
        java.util.List<String> languages = I18n.LANGUAGES;
        String flag = org.daemoxcp.web.i18n.ConsoleLanguage.fromFlag(args, languages,
                v -> System.err.println("--lang " + v + ": the panel has " + String.join(", ", languages)));
        String terminal = flag == null ? org.daemoxcp.web.i18n.ConsoleLanguage.fromTerminal(System.getenv(), languages) : null;
        consoleLanguageAsked = flag != null || terminal != null;
        String panel = consoleLanguageAsked || Main.dbManager == null ? null : Main.dbManager.getPanelLanguage();
        useConsoleLanguage(org.daemoxcp.web.i18n.ConsoleLanguage.choose(flag, terminal, null, panel));
    }

    /**
     * A command for an administrator (--access-code name) speaks the language they chose in the panel, if there is one
     * and if --lang or the terminal have not already given one: the code is for them.
     */
    static void useAdminLanguage(String username) {
        if (consoleLanguageAsked || username == null || Main.dbManager == null) return;
        String own = Main.dbManager.getAdminLanguage(username);
        if (own != null) useConsoleLanguage(org.daemoxcp.web.i18n.ConsoleLanguage.choose(null, null, own, consoleLanguage));
    }

    private static void useConsoleLanguage(String lang) {
        consoleLanguage = lang;
        I18n.setProcessLanguage(consoleLanguage);
        // The buttons of Lanterna's windows too (OK, Cancel, Yes, No): it picks them from the default language
        // (multilang/lanterna-ui_it.properties for Italian, which Lanterna does not have).
        java.util.Locale.setDefault(java.util.Locale.forLanguageTag(consoleLanguage));
    }

    /** The outcome of a console command: the text to show and whether it succeeded. */
    record ConsoleResult(boolean ok, String text) {}

    /** A one-time access code for the named administrator, or for the only one there is. */
    static ConsoleResult accessCode(String username) {
        java.util.List<org.daemoxcp.web.security.AuthStore.Admin> admins = org.daemoxcp.web.security.AuthStore.admins();
        java.util.Optional<org.daemoxcp.web.security.AuthStore.Admin> admin = username != null
                ? org.daemoxcp.web.security.AuthStore.adminByUsername(username)
                : admins.size() == 1 ? java.util.Optional.of(admins.get(0)) : java.util.Optional.empty();
        if (admin.isEmpty()) {
            return new ConsoleResult(false, username != null ? I18n.tr("console.access.noSuch", java.util.Map.of("name", username))
                    : I18n.tr("console.access.specify", java.util.Map.of("names", String.join(", ", admins.stream().map(org.daemoxcp.web.security.AuthStore.Admin::username).toList()))));
        }
        String code = org.daemoxcp.web.security.LoginCodes.issueConsoleCode(admin.get());
        return new ConsoleResult(true, I18n.tr("console.access.code", java.util.Map.of("name", admin.get().username(), "code", org.daemoxcp.web.security.LoginCodes.grouped(code))));
    }

    /**
     * From the terminal menu: the emergency access code, for when passkey and email are not
     * enough. Always available to whoever has access to the server, for any administrator.
     */
    static void emergencyAccess(MultiWindowTextGUI gui) {
        String title = I18n.tr("console.access.title");
        java.util.List<String> names = org.daemoxcp.web.security.AuthStore.admins().stream()
                .map(org.daemoxcp.web.security.AuthStore.Admin::username).toList();
        String text;
        if (names.isEmpty()) {
            text = I18n.tr("console.access.noAdmin");
        } else {
            String chosen = names.size() == 1 ? names.get(0)
                    : new com.googlecode.lanterna.gui2.dialogs.ListSelectDialogBuilder<String>()
                            .setTitle(title).setDescription(I18n.tr("console.access.which"))
                            .addListItems(names.toArray(new String[0])).build().showDialog(gui);
            if (chosen == null) return;
            text = accessCode(chosen).text();
        }
        // The console's message window, which wraps its text: until 12/12/2026 this one was built here and did not, and
        // the code's instructions were cut at the terminal's edge (WelcomeTest checked the wrap, not that it was used).
        new org.daemoxcp.web.gui.Welcome(title, text, MessageDialogButton.OK).show(gui);
    }

    /** At startup: if no administrator can log in, how to do it. */
    static void warnIfNoLogin() {
        boolean someoneCanLogIn = org.daemoxcp.web.security.AuthStore.admins().stream().anyMatch(a ->
                a.hasEmail() || !org.daemoxcp.web.security.AuthStore.passkeysOf(a.id()).isEmpty());
        if (!someoneCanLogIn)
            System.out.println(Main.ANSI_YELLOW + "No administrator has a login email or a passkey yet. Get a one-time code with:\n"
                    + "  java -jar daemoxcp-web.jar --access-code" + Main.ANSI_RESET);
    }

    public static void changeRootPassword(DatabaseManager dbManager, MultiWindowTextGUI gui) {
        try {
            String currentPassword = "";
            try (ResultSet result = dbManager.get_data_config()) {
                if (result.next()) {
                    currentPassword = org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword();
                }
            }

            String newPassword = showTextInputDialog(gui, I18n.tr("console.rootPw.title"), I18n.tr("console.rootPw.ask"));

            // Refused as typed (rule r4), with the rule of the configuration's form: never trimmed, never any text.
            String problem = newPassword == null || newPassword.isEmpty() ? null : org.daemoxcp.web.gui.ModifyData.mysqlPasswordProblem(newPassword);
            if (problem != null) {
                new Welcome(I18n.tr("console.errorTitle"), problem).show(gui);
                return;
            }
            if (newPassword != null && !newPassword.isEmpty()) {
                // With JDBC and a parameter: no password on the command line (visible with ps)
                // and no new password pasted inside the SQL.
                try (java.sql.Connection c = dbManager.newMysqlRootConnection(currentPassword);
                     java.sql.PreparedStatement p = c.prepareStatement("ALTER USER 'root'@'localhost' IDENTIFIED BY ?")) {
                    p.setString(1, newPassword);
                    p.execute();
                } catch (java.sql.SQLException e) {
                    Welcome error = new Welcome(I18n.tr("console.errorTitle"), I18n.tr("console.rootPw.failed", java.util.Map.of("error", String.valueOf(e.getMessage()))));
                    error.show(gui);
                    return;
                }
                if (dbManager.updateMySQLPassword(newPassword)) {
                    Welcome success = new Welcome(I18n.tr("console.doneTitle"), I18n.tr("console.rootPw.done"));
                    success.show(gui);
                } else {
                    Welcome error = new Welcome(I18n.tr("console.errorTitle"), I18n.tr("console.rootPw.notSaved"));
                    error.show(gui);
                }
            }
        } catch (Exception e) {
            e.printStackTrace();
            Welcome error = new Welcome(I18n.tr("console.errorTitle"), I18n.tr("console.genericError", java.util.Map.of("error", String.valueOf(e.getMessage()))));
            error.show(gui);
        }
    }
}
