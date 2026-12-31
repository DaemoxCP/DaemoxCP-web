package org.daemoxcp.web.gui;

import com.googlecode.lanterna.TerminalSize;
import com.googlecode.lanterna.gui2.DefaultWindowManager;
import com.googlecode.lanterna.gui2.EmptySpace;
import com.googlecode.lanterna.gui2.MultiWindowTextGUI;
import com.googlecode.lanterna.input.KeyStroke;
import com.googlecode.lanterna.input.KeyType;
import com.googlecode.lanterna.screen.TerminalScreen;
import com.googlecode.lanterna.terminal.virtual.DefaultVirtualTerminal;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.db.DatabaseManager;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.security.AuthStore;
import org.daemoxcp.web.security.PanelCertificate;
import org.daemoxcp.web.system.OutsideCheck;

import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.List;

/**
 * Menu option 2 one question at a time (GuidedSetup), driven key by key on a terminal that is not there, of 80 x 24: the
 * smallest a person can have. Every window is read as it is drawn: its text, its field and its buttons all inside the
 * screen, in both languages. The mistakes of a first installation, one after the other: an address for the name, a name
 * that is not in the DNS, the key pasted for the certificate, a certificate for another name, a key of another
 * certificate. Then what is saved, read back from the panel's database.
 *
 * From a folder that links src/, with a database/ folder of its own, where openssl is:
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.gui.GuidedSetupTest
 */
public class GuidedSetupTest {

    static int failed = 0;
    static final PrintStream OUT = System.out;
    static int COLUMNS = 80, ROWS = 24;
    static final String NAME = "web1.example.net";

    static void check(String what, boolean ok) {
        OUT.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static DefaultVirtualTerminal terminal;
    static Thread menu;
    static volatile Throwable broken;

    /** The screen as it is drawn now. */
    static String screen() {
        StringBuilder b = new StringBuilder();
        for (int r = 0; r < ROWS; r++) {
            for (int c = 0; c < COLUMNS; c++) b.append(terminal.getCharacter(c, r).getCharacterString());
            b.append('\n');
        }
        return b.toString();
    }

    /** The words of the screen in one line, without the frames: a text can be looked for however it is wrapped. */
    static String words(String s) {
        return s.replaceAll("[\\u2500-\\u257F]", " ").replaceAll("\\s+", " ");
    }

    /** Waits until the screen has the text (however wrapped), at most ten seconds; the screen. */
    static String until(String text) throws InterruptedException {
        String wanted = words(text).trim(), s = "";
        for (int i = 0; i < 200 && broken == null; i++) {
            s = screen();
            if (words(s).contains(wanted)) {
                // Drawn whole, and still there: the window of an instant is not the one waited for.
                Thread.sleep(60);
                s = screen();
                if (words(s).contains(wanted)) return s;
            }
            Thread.sleep(50);
        }
        return s;
    }

    static boolean shows(String text) throws InterruptedException {
        boolean yes = words(until(text)).contains(words(text).trim());
        if (!yes) OUT.println(screen());
        return yes;
    }

    static void key(KeyType... keys) {
        for (KeyType k : keys) terminal.addInput(new KeyStroke(k));
    }

    static void type(String text) {
        for (char c : text.toCharArray()) terminal.addInput(c == '\n' ? new KeyStroke(KeyType.Enter) : new KeyStroke(c, false, false));
    }

    /** The first line of a text of the language: enough to know which window is open. */
    static String t(String key, String... v) {
        java.util.Map<String, String> m = new java.util.HashMap<>();
        for (int i = 0; i < v.length; i += 2) m.put(v[i], v[i + 1]);
        return I18n.t(lang, key, m);
    }

    static String lang = "en";

    /** The lines of the activity log, who, what and the details; and none left for the next time. */
    static String actions() throws Exception {
        StringBuilder all = new StringBuilder();
        try (var p = Main.dbManager.get_connection().prepareStatement("SELECT actor || ' ' || action || ' ' || detail FROM audit_log ORDER BY id"); var r = p.executeQuery()) {
            while (r.next()) all.append(r.getString(1)).append("; ");
        }
        try (var p = Main.dbManager.get_connection().prepareStatement("DELETE FROM audit_log")) { p.executeUpdate(); }
        return all.toString();
    }

    static void open() throws Exception {
        terminal = new DefaultVirtualTerminal(new TerminalSize(COLUMNS, ROWS));
        TerminalScreen screen = new TerminalScreen(terminal);
        screen.startScreen();
        String l = lang;
        menu = new Thread(() -> {
            try {
                I18n.setCurrent(l);
                new ModifyData(Main.dbManager).open(new MultiWindowTextGUI(screen, new DefaultWindowManager(), new EmptySpace()));
            } catch (Throwable e) {
                broken = e;
            }
        }, "menu");
        menu.setDaemon(true);
        menu.start();
    }

    /** A step's window: its title, its whole text and its buttons, all on the screen. */
    static void step(String title, String text, String... buttons) throws InterruptedException {
        String s = until(buttons[buttons.length - 1]);
        boolean whole;
        StringBuilder missing;
        // The window before may have had the same button, and a window is drawn a piece at a time: looked at again for 5 s.
        long end = System.nanoTime() + 5_000_000_000L;
        while (true) {
            whole = shows(title) && shows(text);
            missing = new StringBuilder();
            for (String b : buttons) if (!words(screen()).contains(b)) missing.append(" [").append(b).append(']');
            if (whole && missing.isEmpty() || System.nanoTime() > end) break;
            Thread.sleep(50);
        }
        check(lang + ": \"" + title + "\" fits in " + COLUMNS + " x " + ROWS + ", text and buttons" + missing, whole && missing.isEmpty());
        if (!whole || !missing.isEmpty()) OUT.println(s);
    }

    static String saved(String column) throws Exception {
        try (var r = Main.dbManager.get_data_config()) { r.next(); return String.valueOf(r.getString(column)); }
    }

    /**
     * The whole form on this terminal: every name whole, the buttons, and what each field wants once one is in it, down to
     * the last. Until 26/12/2026 it wanted a larger one, and here it lost names and explanations, more in Italian.
     */
    static void form(String wants, List<String> names, List<String> hints) throws Exception {
        open();
        until(t("console.guide.allTogether"));
        key(KeyType.ArrowDown, KeyType.Enter);
        until(t(wants));
        String what = lang + "" + ", the whole form in " + COLUMNS + " x " + ROWS + ": ";
        String s = screen();
        List<String> cut = new java.util.ArrayList<>();
        for (String n : names) if (!s.contains(t(n))) cut.add(t(n));
        check(what + "every name whole" + (cut.isEmpty() ? "" : ", but " + cut), cut.isEmpty());
        check(what + "its frame whole, and both buttons", s.lines().filter(r -> r.contains("\u2514")).count() >= 3 && shows(t("console.save").strip()));
        if (!cut.isEmpty()) OUT.println(s);
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (int i = 0; i < names.size() * 2; i++) {
            Thread.sleep(120);
            for (String h : hints) if (words(screen()).contains(words(h).trim())) seen.add(h);
            key(KeyType.Tab);
        }
        check(what + "what each field wants, whole when one is in it (" + seen.size() + " of " + hints.size() + ")", seen.containsAll(hints));
        key(KeyType.Escape);
        menu.interrupt();
    }

    /** The whole form, with one field written again (the last "gone" characters taken away first), and Save. */
    static void whole(int field, int gone, String text) throws Exception {
        open();
        until(t("console.guide.allTogether"));
        key(KeyType.ArrowDown, KeyType.Enter);
        until(t("console.allowedChars"));
        // Each field has its Clear button beside it
        for (int i = 0; i < field * 2; i++) key(KeyType.Tab);
        key(KeyType.End);
        for (int i = 0; i < gone; i++) key(KeyType.Backspace);
        type(text);
        for (int i = field * 2; i < 18; i++) key(KeyType.Tab);
        key(KeyType.Enter);
    }

    /** The message closed, then the form, without saving. */
    static void leave() throws Exception {
        key(KeyType.Enter);
        Thread.sleep(200);
        key(KeyType.Escape);
        menu.join(3000);
        menu.interrupt();
    }

    public static void main(String[] args) throws Exception {
        org.daemoxcp.web.security.TestHooks.secretsIn(Paths.get("config"));
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        Main.dbManager = new DatabaseManager();
        if (Main.dbManager.check_tables() < 2) { Main.dbManager.create_tables(); Main.dbManager.insert_data_default(); }
        Main.dbManager.ensureAuthTablesExist();
        AuthStore.migrate();
        System.setOut(OUT);
        PanelCertificate.Pair right = PanelCertificate.generate(NAME), other = PanelCertificate.generate("mail1.example.net");
        if (right == null || other == null) { OUT.println("openssl did not make the certificates"); System.exit(2); }

        OUT.println("== The checks by themselves ==");
        I18n.setCurrent("en");
        for (String bad : new String[]{"127.0.0.1", "2001:db8::1", "localhost", "https://web1.example.net", "web1.example.net:2096", "", "*.example.net"})
            check("\"" + bad + "\" is not a panel's name", GuidedSetup.nameProblem(bad, List.of()) != null);
        check("a good name", GuidedSetup.nameProblem(NAME, List.of("shop.example.org")) == null);
        check("  its sites not known: not a reason to stop", GuidedSetup.nameProblem(NAME, null) == null);
        check("a site's name refused, saying so", String.valueOf(GuidedSetup.nameProblem("shop.example.org", List.of("shop.example.org"))).contains("shop.example.org"));
        Instant now = Instant.now();
        check("the right certificate", GuidedSetup.certificateProblem(NAME, right.certificate(), now) == null);
        check("  none: allowed", GuidedSetup.certificateProblem(NAME, "", now) == null);
        check("the key in the certificate's place: said", I18n.tr("console.guide.cert.isKey").equals(GuidedSetup.certificateProblem(NAME, right.key(), now)));
        check("a certificate for another name: said, with both", String.valueOf(GuidedSetup.certificateProblem(NAME, other.certificate(), now)).contains("mail1.example.net"));
        check("an expired one: said", I18n.tr("console.tls.expired").equals(GuidedSetup.certificateProblem(NAME, right.certificate(), now.plusSeconds(40L * 365 * 86400))));
        check("a file that is not there: said, with its path", String.valueOf(GuidedSetup.certificateProblem(NAME, "/root/not-here.pem", now)).contains("/root/not-here.pem"));
        check("the right key", GuidedSetup.keyProblem(NAME, right.certificate(), right.key(), now) == null);
        check("the certificate in the key's place: said", I18n.tr("console.guide.key.isCert").equals(GuidedSetup.keyProblem(NAME, right.certificate(), right.certificate(), now)));
        check("another certificate's key: said", I18n.tr("console.tls.keyOther").equals(GuidedSetup.keyProblem(NAME, right.certificate(), other.key(), now)));
        check("no key: said", I18n.tr("console.guide.key.empty").equals(GuidedSetup.keyProblem(NAME, right.certificate(), "", now)));
        check("the user name and the email by the form's own rules", GuidedSetup.whoProblems("Admin", "").isEmpty()
                && GuidedSetup.whoProblems("Admin", "me@example.net").isEmpty() && GuidedSetup.whoProblems("1x", "me@").size() == 2);

        // The DNS of the test: first not there, then without the proxy, then right.
        List<OutsideCheck.Answer> dns = new java.util.concurrent.CopyOnWriteArrayList<>();
        List<String> looked = new java.util.concurrent.CopyOnWriteArrayList<>();
        GuidedSetup.lookUp = (n, p) -> {
            looked.add(n + ":" + p);
            return dns.isEmpty() ? null : new OutsideCheck.Result(dns.remove(0), n, p, 0, "198.51.100.7, 2001:db8:1:2::7");
        };

        for (String l : new String[]{"en", "it"}) {
            lang = l;
            I18n.setCurrent(l);
            looked.clear();
            OUT.println("\n== " + l + ": from the first question to the last, with every mistake ==");
            Main.dbManager.update_config("127.0.0.1", "2096", "", "", "", "dxcp-", "Admin");
            open();
            String[] nameButtons = {t("console.guide.next"), t("console.cancel")};
            String[] pemButtons = {t("console.guide.next"), t("console.guide.back"), t("console.clear"), t("console.cancel")};
            step(t("console.cfg.title"), t("console.guide.choose"), t("console.guide.stepByStep"), t("console.guide.allTogether"), t("console.cancel"));
            key(KeyType.Enter);
            step(t("console.guide.name.title"), t("console.guide.name.text"), nameButtons);
            check("  the field is empty: 127.0.0.1 is not proposed as a name", !screen().contains("127.0.0.1"));
            type("127.0.0.1");
            key(KeyType.Enter, KeyType.Enter);
            check("  an address: refused, saying how a name is made", shows(t("console.guide.name.notName", "name", "127.0.0.1")));
            key(KeyType.Enter);
            until(t("console.guide.name.text"));
            for (int i = 0; i < 9; i++) key(KeyType.Backspace);
            key(KeyType.End);
            for (int i = 0; i < 9; i++) key(KeyType.Backspace);
            type("Web1.example.net");
            dns.add(OutsideCheck.Answer.NOT_FOUND);
            dns.add(OutsideCheck.Answer.DNS_ONLY);
            key(KeyType.Enter, KeyType.Enter);
            step(t("console.guide.name.title"), t("server.outside.notFound.fix", "name", NAME, "addresses", "198.51.100.7, 2001:db8:1:2::7"),
                    t("console.guide.again"), t("console.guide.back"), t("console.guide.goOn"));
            key(KeyType.Enter);
            step(t("console.guide.name.title"), t("server.outside.dnsOnly.fix", "name", NAME, "port", "2096"),
                    t("console.guide.again"), t("console.guide.back"), t("console.guide.goOn"));
            key(KeyType.Enter);
            step(t("console.guide.cert.title"), t("console.guide.cert.text", "name", NAME), pemButtons);
            check("  the DNS asked again each time, with the name in small letters and the panel's port " + looked,
                    looked.equals(List.of(NAME + ":2096", NAME + ":2096", NAME + ":2096")));
            type(right.key());
            key(KeyType.Tab, KeyType.Enter);
            check("  the key pasted for the certificate: said", shows(t("console.guide.cert.isKey")));
            key(KeyType.Enter);
            until(t("console.clear"));
            // Tab to Next, Back, Clear: the box is emptied and has the focus again.
            key(KeyType.Tab, KeyType.Tab, KeyType.Tab, KeyType.Enter);
            Thread.sleep(200);
            type(other.certificate());
            key(KeyType.Tab, KeyType.Enter);
            check("  a certificate for another name: said, with both names",
                    shows(t("console.tls.notCovered", "host", NAME, "names", "mail1.example.net")) || screen().contains("mail1.example.net"));
            key(KeyType.Enter);
            until(t("console.clear"));
            key(KeyType.Tab, KeyType.Tab, KeyType.Tab, KeyType.Enter);
            Thread.sleep(200);
            type(right.certificate());
            key(KeyType.Tab, KeyType.Enter);
            step(t("console.guide.key.title"), t("console.guide.key.text"), pemButtons);
            type(other.key());
            key(KeyType.Tab, KeyType.Enter);
            check("  another certificate's key: said", shows(t("console.tls.keyOther")));
            key(KeyType.Enter);
            until(t("console.guide.key.given"));
            check("  a key already given is not written on the screen", !screen().contains("PRIVATE KEY-----\n") && !screen().contains(other.key().split("\n")[1].substring(0, 20)));
            // In one language the box is emptied first; in the other the right key goes beside the sentence and takes its place.
            if (l.equals("it")) key(KeyType.Tab, KeyType.Tab, KeyType.Tab, KeyType.Enter);
            Thread.sleep(200);
            type(right.key());
            key(KeyType.Tab, KeyType.Enter);
            step(t("console.guide.who.title"), t("console.guide.who.text"), t("console.guide.who.name"), t("console.guide.who.email"),
                    t("console.guide.next"), t("console.guide.back"), t("console.cancel"));
            check("  nothing saved before the last yes", saved("panel_ip").equals("127.0.0.1"));
            key(KeyType.Tab);
            // The second time the address is there already, proposed again.
            if (l.equals("en")) type("me@example.net");
            else check("  the email of before proposed", shows("me@example.net"));
            key(KeyType.Tab, KeyType.Enter);
            step(t("console.confirmTitle"), t("console.confirmSave"), NAME, "me@example.net");
            // Cancel has the focus: Tab to OK.
            key(KeyType.Tab, KeyType.Enter);
            check("  saved, and when the panel uses it", shows(org.daemoxcp.web.system.ServiceStart.on()
                    ? t("console.guide.saved", "service", "daemoxcp_web") : t("console.guide.savedOff")));
            key(KeyType.Enter);
            menu.join(10_000);
            check("  the menu again", !menu.isAlive() && broken == null);
            check("  the name saved in small letters (" + saved("panel_ip") + ")", saved("panel_ip").equals(NAME));
            check("  the certificate and its key", saved("panel_ssl_cert").strip().equals(right.certificate().strip())
                    && Main.dbManager.panelTlsKey().strip().equals(right.key().strip()));
            check("  the email that receives the codes", AuthStore.adminByUsername("Admin").map(a -> "me@example.net".equals(a.email())).orElse(false));
            check("  the port and the prefix as they were", saved("panel_port").equals("2096") && saved("panel_sessions_prefix").equals("dxcp-"));
            String line = actions();
            check("  written in the activity log, without the address and the key (" + line + ")", line.startsWith("root@server PANEL_SETTINGS name 127.0.0.1 -> " + NAME + ", certificate changed; ")
                    && line.contains("root@server PANEL_SETTINGS sign-in email changed; ") == l.equals("en") && !line.contains("@example") && !line.contains("BEGIN"));

            OUT.println("\n== " + l + ": leaving halfway, and going back ==");
            open();
            until(t("console.guide.stepByStep"));
            key(KeyType.Enter);
            check("the name of before proposed", shows(t("console.guide.name.title")) && until(NAME).contains(NAME));
            key(KeyType.Enter, KeyType.Enter);
            until(t("console.guide.cert.title"));
            key(KeyType.Tab, KeyType.Tab, KeyType.Enter);
            check("Back: the name's question again", shows(t("console.guide.name.title")));
            key(KeyType.Enter, KeyType.Enter);
            until(t("console.guide.cert.title"));
            key(KeyType.Tab, KeyType.Enter);
            check("the key saved is said to be there, and is not on the screen", until(t("console.guide.key.given")).contains(t("console.guide.key.given"))
                    && !screen().contains(right.key().split("\n")[1].substring(0, 20)));
            key(KeyType.Tab, KeyType.Enter);
            check("  left as it is, it is the key's: on to the next",
                    until(t("console.guide.who.title")).contains(t("console.guide.who.title")));
            key(KeyType.Escape);
            menu.join(10_000);
            check("Esc: out, nothing changed", !menu.isAlive() && saved("panel_ip").equals(NAME));
        }

        OUT.println("\n== The whole form: another administrator's name and address, and the chain alone ==");
        lang = "en";
        I18n.setCurrent("en");
        long second = AuthStore.createAdmin("Other");
        check("a second administrator, with an address", second > 0 && AuthStore.setEmail(second, "other@example.net"));
        actions();
        whole(6, 5, "Other");
        check("another administrator's name: said, before anything is saved", shows(t("server.admins.usernameTaken")));
        leave();
        whole(7, "me@example.net".length(), "other@example.net");
        check("another administrator's address: said, before anything is saved", shows(t("server.account.email.taken")));
        leave();
        check("  nothing changed, nothing written in the activity log", saved("panel_username").equals("Admin") && AuthStore.adminByUsername("Admin").isPresent()
                && AuthStore.adminById(second).map(a -> a.username().equals("Other") && "other@example.net".equals(a.email())).orElse(false) && actions().isEmpty());
        whole(4, 0, right.certificate());
        until(t("console.confirmSave"));
        key(KeyType.Tab, KeyType.Enter);
        until(t("console.savedText"));
        for (int i = 0; i < 100 && saved("panel_ssl_origin_cert").isBlank(); i++) Thread.sleep(50);
        Thread.sleep(300);
        String chain = actions();
        check("the chain alone changed: the certificate's line is there (" + chain + ")", saved("panel_ssl_origin_cert").strip().equals(right.certificate().strip())
                && chain.equals("root@server PANEL_SETTINGS certificate changed; "));
        leave();

        OUT.println("\n== The whole form, in the same terminal ==");
        for (String readme : new String[]{"README.md", "README.it.md"}) {
            String s = java.nio.file.Files.readString(Paths.get("src").toRealPath().getParent().resolve(readme));
            check(readme + " asks for that terminal and no larger one", s.contains(COLUMNS + " × " + ROWS) && !s.contains("110 ×"));
        }
        for (String l : new String[]{"en", "it"}) {
            lang = l;
            I18n.setCurrent(l);
            form("console.allowedChars", List.of("console.cfg.port", "console.cfg.host", "console.cfg.cert", "console.cfg.key",
                    "console.cfg.chain", "console.cfg.prefix", "console.cfg.username", "console.cfg.email", "console.cfg.mysql"),
                    List.of(t("console.cfg.portHint"), t("console.cfg.hostHint"), t("console.cfg.pemHint"), t("console.cfg.emailHint"), "(4-128)"));
        }

        if (broken != null) broken.printStackTrace(OUT);
        OUT.println(failed == 0 && broken == null ? "\n  ALL OK" : "\n  " + failed + " FAILED");
        System.exit(failed == 0 && broken == null ? 0 : 1);
    }
}
