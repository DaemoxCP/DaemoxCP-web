package org.daemoxcp.web.gui;

import com.googlecode.lanterna.gui2.*;
import com.googlecode.lanterna.gui2.dialogs.MessageDialogButton;
import org.daemoxcp.web.security.ServerActions;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.security.PemTls;
import org.daemoxcp.web.db.DatabaseManager;
import org.daemoxcp.web.system.OwnPorts;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Menu option 2: name, port and certificate of the panel, the administrator and the MySQL root password the
 * panel uses. As in the mail panel:
 * <ul>
 *   <li>certificate, key and chain are pasted as PEM or given as the path of a file (for example the Cloudflare
 *       Origin Certificate copied with scp), and before saving they are checked (PemTls): readable, valid
 *       now, covering the panel name, a key that really is the certificate's own;</li>
 *   <li>the texts come from the language files, and in the confirmations Cancel is the first button;</li>
 *   <li>the form fits in a 120x40 terminal: before, the three PEM boxes were five lines tall and the form
 *       needed more than 60.</li>
 * </ul>
 * The MySQL root password is no longer shown: the box is empty and masked, and empty means "leave it as it is".
 * Before, it appeared in clear text on screen to whoever opened the form.
 *
 * <p>The same data one question at a time: {@link GuidedSetup}, which the option proposes first (23/12/2026).
 */
public class ModifyData {
    private FormLayout.Box panelPort;
    private FormLayout.Box panelHost;
    private FormLayout.Box panelSslCert;
    private FormLayout.Box panelSslCertKey;
    private final GivenKey givenKey = new GivenKey();
    private FormLayout.Box panelSslChain;
    private FormLayout.Box panelSessionPrefix;
    private FormLayout.Box panelUsername;
    private FormLayout.Box panelAdminEmail;
    private FormLayout.Box panelMysqlRootPassword;
    private Button submitButton;
    private Button exitButton;
    private final DatabaseManager database_manager;
    private MultiWindowTextGUI gui;
    private Window window;
    /** The port saved now: it is not asked again whose it is (OwnPorts). */
    private int savedPort = -1;

    private static final Pattern PASSWORD_PATTERN = Pattern.compile("^[a-zA-Z0-9!@#$%^&*()_+\\-=\\[\\]{}|;:,.?]{4,128}$");
    // While an address is typed: printable ASCII without spaces. The address itself is checked whole by rule r4's
    // profile (InputProfiles.EMAIL, through SmtpClient.isValidEmail), the one place that keeps its rule.
    private static final Pattern EMAIL_TYPING = Pattern.compile("[!-~]*");
    private static final Pattern PORT_PATTERN = Pattern.compile("^[0-9]{1,5}$");
    /**
     * The panel's address: a name, an IPv4 address, or an IPv6 address bare or in brackets (26/11/2026: before, an
     * IPv6 address was refused, while the panel itself answers to one: SSLWebServer.hostAllowed). Pure.
     */
    public static boolean validHost(String host) {
        return org.daemoxcp.web.util.HostLiteral.field(host) != null;
    }

    /** What is saved: an IPv6 address short and without brackets, anything else as it was typed. Pure. */
    public static String hostToSave(String host) {
        String kept = org.daemoxcp.web.util.HostLiteral.field(host);
        return kept == null ? host : kept;
    }
    private static final Pattern PREFIX_PATTERN = Pattern.compile("^[a-zA-Z0-9_-]{1,20}$");


    // Rule r4's profile username (InputProfiles.USERNAME): a letter first.
    private static final String USERNAME_HINT = "[A-Z a-z] [A-Z a-z 0-9 _ -] (3-32)";
    private static final String PASSWORD_HINT = "[a-z A-Z 0-9 ! @ # $ % ^ & * ( ) _ + - = [ ] { } | ; : , . ?] (4-128)";
    private static final String PREFIX_HINT = "[a-z A-Z 0-9 _ -] (1-20)";

    public ModifyData(DatabaseManager dbmanager) {
        this.database_manager = dbmanager;
        initializeComponents();
        loadDataFromDatabase();
    }

    private void initializeComponents() {
        this.panelPort = new FormLayout.Box(1);
        this.panelHost = new FormLayout.Box(1);
        this.panelSslCert = new FormLayout.Box(3);
        this.panelSslCertKey = new FormLayout.Box(3);
        this.panelSslChain = new FormLayout.Box(2);
        this.panelSessionPrefix = new FormLayout.Box(1);
        this.panelUsername = new FormLayout.Box(1);
        this.panelAdminEmail = new FormLayout.Box(1);
        this.panelMysqlRootPassword = new FormLayout.Box(1);
        panelMysqlRootPassword.setMask('*');

        // While typing only the allowed characters get through; the real check is in validateInputs
        panelPort.setValidationPattern(Pattern.compile("[0-9]*"));
        // Colons and brackets too: an IPv6 address (HostLiteral)
        panelHost.setValidationPattern(Pattern.compile("[a-zA-Z0-9.:\\[\\]-]*"));
        panelSessionPrefix.setValidationPattern(Pattern.compile("[a-zA-Z0-9_-]*"));
        panelUsername.setValidationPattern(Pattern.compile("[a-zA-Z0-9_-]*"));
        panelAdminEmail.setValidationPattern(EMAIL_TYPING);
        panelMysqlRootPassword.setValidationPattern(Pattern.compile("[a-zA-Z0-9!@#$%^&*()_+\\-=\\[\\]{}|;:,.?]*"));

        this.submitButton = new Button(I18n.tr("console.save"), this::onSubmit);
        this.exitButton = new Button(I18n.tr("console.exit"), this::onExit);
    }

    private void loadDataFromDatabase() {
        try (ResultSet result = this.database_manager.get_data_config()) {
            if (result.next()) {
                setTextSafe(panelPort, result.getString("panel_port"));
                savedPort = OwnPorts.number(result.getString("panel_port"));
                setTextSafe(panelHost, result.getString("panel_ip"));
                setTextSafe(panelSslCert, result.getString("panel_ssl_cert"));
                panelSslCertKey.setText(givenKey.shown(database_manager.panelTlsKey()));
                setTextSafe(panelSslChain, result.getString("panel_ssl_origin_cert"));
                setTextSafe(panelSessionPrefix, result.getString("panel_sessions_prefix"));
                setTextSafe(panelUsername, result.getString("panel_username"));
                // The administrator's login email (encrypted in the database)
                org.daemoxcp.web.security.AuthStore.adminByUsername(result.getString("panel_username"))
                        .ifPresent(a -> setTextSafe(panelAdminEmail, a.email()));
                // Not the MySQL root password: it stays in the secrets file, and the empty box leaves it as it is
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to load data from database", e);
        }
    }

    /** The fields the guided version asks about, or needs. */
    enum Field { PORT, HOST, CERTIFICATE, KEY, USERNAME, EMAIL }

    String value(Field f) {
        TextBox box = switch (f) {
            case PORT -> panelPort;
            case HOST -> panelHost;
            case CERTIFICATE -> panelSslCert;
            case KEY -> null;
            case USERNAME -> panelUsername;
            case EMAIL -> panelAdminEmail;
        };
        return box == null ? givenKey.meant(panelSslCertKey.getText()) : box.getText();
    }

    /** What is saved now, as a fingerprint: a running panel is started again only when something changed. */
    public static String saved() {
        try (ResultSet r = org.daemoxcp.web.Main.dbManager.get_data_config()) {
            if (!r.next()) return "";
            StringBuilder b = new StringBuilder();
            for (String c : List.of("panel_port", "panel_ip", "panel_ssl_cert", "panel_ssl_origin_cert", "panel_sessions_prefix")) b.append(r.getString(c)).append('\n');
            return b.append(org.daemoxcp.web.Main.dbManager.panelTlsKey()).toString();
        } catch (SQLException e) {
            return "";
        }
    }

    /** The menu's step 2: one question at a time, or the whole form. */
    public void open(MultiWindowTextGUI gui) {
        int how = MenuPages.pick(gui, I18n.tr("console.cfg.title"), I18n.tr("console.guide.choose"),
                I18n.tr("console.guide.stepByStep"), I18n.tr("console.guide.allTogether"), I18n.tr("console.cancel"));
        if (how == 0) new GuidedSetup(gui, this).run();
        else if (how == 1) show(gui);
    }

    /**
     * What the guided version asked, checked and saved as the form does; everything else stays as it was. A chain
     * belongs to its certificate: a new certificate goes without the chain of the one before. True when saved.
     */
    boolean saveFromGuide(MultiWindowTextGUI gui, String host, String certificate, String key, String username, String email) {
        this.gui = gui;
        if (!certificate.strip().equals(typed().cert().strip())) panelSslChain.setText("");
        panelHost.setText(host);
        panelSslCert.setText(certificate);
        panelSslCertKey.setText(givenKey.shown(key));
        panelUsername.setText(username);
        panelAdminEmail.setText(email);
        return submit();
    }

    /** setText(null) crashes Lanterna: a missing value is an empty box. */
    private static void setTextSafe(TextBox textBox, String value) {
        textBox.setText(value == null ? "" : value);
    }

    public void show(MultiWindowTextGUI gui) {
        this.gui = gui;
        FormLayout form = new FormLayout()
                .add(I18n.tr("console.cfg.port"), panelPort, I18n.tr("console.cfg.portHint"))
                .add(I18n.tr("console.cfg.host"), panelHost, I18n.tr("console.cfg.hostHint"))
                .add(I18n.tr("console.cfg.cert"), panelSslCert, I18n.tr("console.cfg.pemHint"))
                .add(I18n.tr("console.cfg.key"), panelSslCertKey, I18n.tr("console.cfg.pemHint"))
                .add(I18n.tr("console.cfg.chain"), panelSslChain, I18n.tr("console.cfg.pemHint"))
                .add(I18n.tr("console.cfg.prefix"), panelSessionPrefix, PREFIX_HINT)
                .add(I18n.tr("console.cfg.username"), panelUsername, USERNAME_HINT)
                .add(I18n.tr("console.cfg.email"), panelAdminEmail, I18n.tr("console.cfg.emailHint"))
                .add(I18n.tr("console.cfg.mysql"), panelMysqlRootPassword, I18n.tr("console.cfg.mysqlHint", Map.of("chars", PASSWORD_HINT)));
        this.window = form.window(gui.getScreen().getTerminalSize(), I18n.tr("console.cfg.title"), "",
                I18n.tr("console.cfg.settings"), I18n.tr("console.allowedChars"), this::onExit, submitButton, exitButton);
        Page.open(gui, window);
    }

    private String resolvedCert = "", resolvedKey = "", resolvedChain = "";
    private PemTls.Check certCheck;

    /** The fields as typed: what is checked and what is saved, never trimmed. */
    record Typed(String port, String host, String prefix, String username, String email, String mysqlPassword,
                 String cert, String key, String chain) { }

    private Typed typed() {
        return new Typed(panelPort.getText(), panelHost.getText(), panelSessionPrefix.getText(), panelUsername.getText(),
                panelAdminEmail.getText(), panelMysqlRootPassword.getText(), panelSslCert.getText(), value(Field.KEY),
                panelSslChain.getText());
    }

    /**
     * What is wrong with the fields as typed, one line each; empty if nothing. Rule r4: a value with a space at its
     * start or its end is refused with its field's name, never trimmed (until 06/12/2026 every field was trimmed before
     * it was checked, and a MySQL root password ending with a space was saved without it). Certificate, key and chain:
     * a path follows the same rule; a pasted PEM keeps the line ends around it, which are the PEM's own text. Pure: the
     * files of a path are read afterwards.
     */
    static java.util.List<String> problems(Typed t) {
        java.util.List<String> out = new java.util.ArrayList<>();
        String port = t.port();
        if (port.isEmpty()) out.add(I18n.tr("console.cfg.portRequired"));
        else if (!port.equals(port.strip())) out.add(edge("console.cfg.field.port"));
        else if (!PORT_PATTERN.matcher(port).matches()) out.add(I18n.tr("console.cfg.portDigits"));
        else if (Integer.parseInt(port) < 1 || Integer.parseInt(port) > 65535) out.add(I18n.tr("console.cfg.portRange"));

        String host = t.host();
        if (host.isEmpty()) out.add(I18n.tr("console.cfg.hostRequired"));
        else if (!host.equals(host.strip())) out.add(edge("console.cfg.field.host"));
        else if (!validHost(host)) out.add(I18n.tr("console.cfg.hostBad", Map.of("hint", I18n.tr("console.cfg.hostHint"))));

        String prefix = t.prefix();
        if (prefix.isEmpty()) out.add(I18n.tr("console.cfg.prefixRequired"));
        else if (!prefix.equals(prefix.strip())) out.add(edge("console.cfg.field.prefix"));
        else if (!PREFIX_PATTERN.matcher(prefix).matches()) out.add(I18n.tr("console.cfg.prefixBad", Map.of("hint", PREFIX_HINT)));

        String username = t.username();
        if (username.isEmpty()) out.add(I18n.tr("console.cfg.usernameRequired"));
        else if (!username.equals(username.strip())) out.add(edge("console.cfg.field.username"));
        else if (!org.daemoxcp.web.security.InputProfiles.USERNAME.fits(username))
            out.add(I18n.tr("console.cfg.usernameBad", Map.of("hint", USERNAME_HINT)));

        // The login email: optional (one can also log in with the console code), but if present it must be valid
        String email = t.email();
        if (!email.equals(email.strip())) out.add(edge("console.cfg.field.email"));
        else if (!email.isEmpty() && !org.daemoxcp.web.system.SmtpClient.isValidEmail(email))
            out.add(I18n.tr("console.cfg.emailBad", Map.of("hint", I18n.tr("console.cfg.emailHint"))));

        // The MySQL root password: empty leaves it as it is; typed, it must respect the allowed characters
        String mysqlProblem = t.mysqlPassword().isEmpty() ? null : mysqlPasswordProblem(t.mysqlPassword());
        if (mysqlProblem != null) out.add(mysqlProblem);

        // Certificate and key go together. Both empty is allowed: at startup the panel makes a self-signed one.
        String cert = t.cert().strip(), key = t.key().strip();
        if (!cert.isEmpty() && key.isEmpty()) out.add(I18n.tr("console.cfg.keyNeeded"));
        if (cert.isEmpty() && !key.isEmpty()) out.add(I18n.tr("console.cfg.certNeeded"));
        pathAsTyped(t.cert(), "console.cfg.certName", out);
        pathAsTyped(t.key(), "console.cfg.keyName", out);
        pathAsTyped(t.chain(), "console.cfg.chainName", out);
        return out;
    }

    /**
     * What is wrong with a new MySQL root password as typed, or null: the same rule here and in the console's "MySQL
     * root password" (ConsoleCommands), which until 06/12/2026 took any text. Never trimmed (rule r4). Pure.
     */
    public static String mysqlPasswordProblem(String password) {
        if (!password.equals(password.strip())) return edge("console.cfg.field.mysql");
        if (!PASSWORD_PATTERN.matcher(password).matches()) return I18n.tr("console.cfg.mysqlBad", Map.of("hint", PASSWORD_HINT));
        return null;
    }

    private static String edge(String field) {
        return I18n.tr("console.cfg.edgeSpaces", Map.of("field", I18n.tr(field)));
    }

    /** A path typed in a PEM's field: as typed, never trimmed. */
    private static void pathAsTyped(String text, String field, java.util.List<String> out) {
        String s = text.strip();
        if (PemTls.isPath(s) && !s.equals(text)) out.add(edge(field));
    }

    /**
     * All the fields (problems), then certificate, key and chain: the pasted PEM, or read from the file whose path was
     * typed; then the check before saving (PemTls.check).
     *
     * @return the errors, one line each, or null if everything is fine
     */
    private String validateInputs() {
        StringBuilder errors = new StringBuilder();
        Typed t = typed();
        for (String p : problems(t)) line(errors, p);
        int port = OwnPorts.number(t.port());
        String taken = port < 1 ? null : OwnPorts.problem(port, savedPort, OwnPorts::listening);
        if (taken != null) line(errors, taken);
        String others = othersName(t.username(), t.email());
        if (others != null) line(errors, others);
        resolvedCert = resolve(t.cert().strip(), I18n.tr("console.cfg.certName"), errors);
        resolvedKey = resolve(t.key().strip(), I18n.tr("console.cfg.keyName"), errors);
        resolvedChain = resolve(t.chain().strip(), I18n.tr("console.cfg.chainName"), errors);
        certCheck = null;
        if (errors.length() == 0 && !resolvedCert.isEmpty() && !resolvedKey.isEmpty()) {
            certCheck = PemTls.check(t.host(), resolvedCert, resolvedKey, resolvedChain, java.time.Instant.now());
            for (String e : certCheck.errors()) line(errors, e);
        }

        return errors.length() > 0 ? errors.toString() : null;
    }

    /**
     * The name or the address of another administrator, said before anything is saved; null when they are free or this one's own. Until
     * 31/12/2026 the settings took the other's name, the administrator kept theirs, and nothing said so.
     */
    private String othersName(String username, String email) {
        String now = null;
        try (ResultSet r = database_manager.get_data_config()) {
            if (r.next()) now = r.getString("panel_username");
        } catch (SQLException e) {
            // no settings yet: no administrator to compare with
        }
        String mine = now;
        long id = org.daemoxcp.web.security.AuthStore.adminByUsername(mine).or(() -> org.daemoxcp.web.security.AuthStore.adminByUsername(username))
                .map(org.daemoxcp.web.security.AuthStore.Admin::id).orElse(-1L);
        if (org.daemoxcp.web.security.AuthStore.adminByUsername(username).filter(a -> a.id() != id).isPresent()) return I18n.tr("server.admins.usernameTaken");
        if (org.daemoxcp.web.security.AuthStore.adminByEmail(email).filter(a -> a.id() != id).isPresent()) return I18n.tr("server.account.email.taken");
        return null;
    }

    private static void line(StringBuilder errors, String text) {
        errors.append("- ").append(text).append("\n");
    }

    /** The field's PEM: as is, or read from the file if the field is a path. "" if empty; an error if the file is unusable. */
    private static String resolve(String text, String what, StringBuilder errors) {
        if (text.isEmpty()) return "";
        if (!PemTls.isPath(text)) return text;
        try {
            return PemTls.readFile(java.nio.file.Path.of(text));
        } catch (java.io.IOException | java.nio.file.InvalidPathException e) {
            line(errors, what + ": " + e.getMessage());
            return "";
        }
    }

    private void onSubmit() {
        if (submit()) {
            say("console.savedTitle", I18n.tr("console.savedText"));
            window.close();
        }
    }

    private void say(String title, String text) {
        new Welcome(I18n.tr(title), text).show(gui);
    }

    /** The fields checked, the summary, and saved after a yes. True when saved. */
    private boolean submit() {
        String validationErrors = validateInputs();
        if (validationErrors != null) {
            say("console.invalidTitle", I18n.tr("console.invalidText") + "\n\n" + validationErrors);
            return false;
        }

        StringBuilder message = new StringBuilder();
        message.append(I18n.tr("console.cfg.port")).append(" ").append(panelPort.getText()).append("\n");
        message.append(I18n.tr("console.cfg.host")).append(" ").append(panelHost.getText()).append("\n");
        message.append(I18n.tr("console.cfg.prefix")).append(" ").append(panelSessionPrefix.getText()).append("\n");
        message.append(I18n.tr("console.cfg.username")).append(" ").append(panelUsername.getText()).append("\n");
        message.append(I18n.tr("console.cfg.email")).append(" ").append(panelAdminEmail.getText()).append("\n");
        message.append(I18n.tr("console.cfg.mysqlName")).append(" ")
                .append(I18n.tr(panelMysqlRootPassword.getText().isEmpty() ? "console.cfg.mysqlKept" : "console.cfg.mysqlChanged"))
                .append("\n");
        if (certCheck != null) {
            message.append("\n");
            for (String info : certCheck.info()) message.append(info).append("\n");
            for (String w : certCheck.warnings()) message.append(I18n.tr("console.warning")).append(" ").append(w).append("\n");
        } else if (resolvedCert.isEmpty()) {
            message.append("\n").append(I18n.tr("console.cfg.selfSignedAtStart")).append("\n");
        }

        // Cancel first: it is the button that has the focus
        MessageDialogButton result = new Welcome(I18n.tr("console.confirmTitle"), I18n.tr("console.confirmSave") + "\n\n" + message,
                MessageDialogButton.Cancel, MessageDialogButton.OK).show(gui);
        if (result != MessageDialogButton.OK) return false;
        if (saveDataToDatabase()) return true;
        say("console.errorTitle", I18n.tr("console.saveFailed"));
        return false;
    }

    private void onExit() {
        MessageDialogButton result = new Welcome(I18n.tr("console.exitTitle"), I18n.tr("console.exitText"),
                MessageDialogButton.Cancel, MessageDialogButton.OK).show(gui);
        if (result == MessageDialogButton.OK) {
            window.close();
        }
    }

    /** Certificate, key and chain in one text, only to know whether any of the three changed: it goes nowhere. */
    private static String tls(String... pem) {
        StringBuilder b = new StringBuilder();
        for (String s : pem) b.append(s == null ? "" : s.strip()).append('\n');
        return b.toString();
    }

    private boolean saveDataToDatabase() {
        try {
            String username = panelUsername.getText();
            String oldUsername = null, oldHost = "", oldPort = "", oldPrefix = "", oldTls = "";
            try (ResultSet r = database_manager.get_data_config()) {
                if (r.next()) {
                    oldUsername = r.getString("panel_username");
                    oldHost = r.getString("panel_ip");
                    oldPort = r.getString("panel_port");
                    oldPrefix = r.getString("panel_sessions_prefix");
                    oldTls = tls(r.getString("panel_ssl_cert"), database_manager.panelTlsKey(), r.getString("panel_ssl_origin_cert"));
                }
            }
            // The PEM is saved, not the path: the file can disappear, the panel must start again anyway
            if (!database_manager.update_config(
                    hostToSave(panelHost.getText()),
                    panelPort.getText(),
                    resolvedCert.strip(),
                    resolvedKey.strip(),
                    resolvedChain.strip(),
                    panelSessionPrefix.getText(),
                    username)) return false;
            // A line for each thing as soon as it is saved: the next one may stop
            ServerActions.wrote("PANEL_SETTINGS", ServerActions.changes("name", oldHost, hostToSave(panelHost.getText()), "port", oldPort, panelPort.getText(),
                    "certificate!", oldTls, tls(resolvedCert, resolvedKey, resolvedChain), "session prefix!", oldPrefix, panelSessionPrefix.getText()));
            // The MySQL root password in root's secrets file, not in the database; if empty, the previous one stays
            String mysqlPassword = panelMysqlRootPassword.getText();
            if (!mysqlPassword.isEmpty()) {
                org.daemoxcp.web.security.PanelSecrets.setMysqlRootPassword(mysqlPassword);
                ServerActions.wrote("PANEL_SETTINGS", "MySQL root password changed");
            }
            // The administrator and their login email
            long adminId = org.daemoxcp.web.security.AuthStore.adminByUsername(oldUsername)
                    .map(org.daemoxcp.web.security.AuthStore.Admin::id)
                    .orElseGet(() -> org.daemoxcp.web.security.AuthStore.adminByUsername(username)
                            .map(org.daemoxcp.web.security.AuthStore.Admin::id)
                            .orElseGet(() -> org.daemoxcp.web.security.AuthStore.createAdmin(username)));
            if (adminId < 0) return false;
            String email = panelAdminEmail.getText();
            String oldEmail = org.daemoxcp.web.security.AuthStore.adminById(adminId).map(org.daemoxcp.web.security.AuthStore.Admin::email).orElse("");
            boolean renamed = org.daemoxcp.web.security.AuthStore.renameAdmin(adminId, username);
            boolean kept = email.isEmpty() || org.daemoxcp.web.security.AuthStore.setEmail(adminId, email);
            ServerActions.wrote("PANEL_SETTINGS", ServerActions.changes("administrator", oldUsername, renamed ? username : oldUsername,
                    "sign-in email!", oldEmail, email.isEmpty() || !kept ? oldEmail : email));
            return renamed && kept;
        } catch (Exception e) {
            say("console.errorTitle", I18n.tr("console.saveFailedWhy", Map.of("e", String.valueOf(e.getMessage()))));
        }
        return false;
    }
}
