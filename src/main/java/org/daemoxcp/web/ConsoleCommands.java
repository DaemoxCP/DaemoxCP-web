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
