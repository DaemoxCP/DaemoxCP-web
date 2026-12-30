package org.daemoxcp.web;

import com.googlecode.lanterna.TerminalSize;
import com.googlecode.lanterna.gui2.DefaultWindowManager;
import com.googlecode.lanterna.gui2.EmptySpace;
import com.googlecode.lanterna.gui2.MultiWindowTextGUI;
import com.googlecode.lanterna.input.KeyStroke;
import com.googlecode.lanterna.input.KeyType;
import com.googlecode.lanterna.screen.TerminalScreen;
import com.googlecode.lanterna.terminal.virtual.DefaultVirtualTerminal;
import org.daemoxcp.web.db.DatabaseManager;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.security.AuthStore;
import org.daemoxcp.web.security.EmergencyCode;
import org.daemoxcp.web.security.LoginCodes;
import org.daemoxcp.web.security.TestHooks;
import org.daemoxcp.web.system.MenuChoices;
import org.daemoxcp.web.system.MenuFiles;
import org.daemoxcp.web.system.SetupState;
import org.daemoxcp.web.system.SetupState.State;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The terminal menu in the smallest terminal the README asks for, 80 columns by 24 rows, key by key, in both languages: the
 * language asked the first time and changed with L; the first page whole, its steps in order with their states, the next
 * one already selected; every page that opens from it with its texts whole and its button on the screen; an installation at
 * work, one that failed, tried again; the questions of the maintenance, where Enter alone is a no; the emergency code, with
 * its line in the activity log and its email. The panel's data, the installation's and the menu's files are the test's own.
 *
 * Run it from a folder with an empty "database/" in it:
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.TerminalMenuTest [show]     (show: every page printed)
 */
public class TerminalMenuTest {

    static final int COLUMNS = 80, ROWS = 24;
    static int failed = 0;
    static boolean show;
    static DefaultVirtualTerminal terminal;
    static volatile Throwable broken;
    static Thread menu;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) { failed++; if (terminal != null) System.out.println(screen()); }
    }

    static String screen() {
        StringBuilder b = new StringBuilder();
        for (int r = 0; r < ROWS; r++) {
            for (int c = 0; c < COLUMNS; c++) b.append(terminal.getCharacter(c, r).getCharacterString());
            b.append('\n');
        }
        return b.toString();
    }

    /** The words in one line, without the frames: a text is found however it is wrapped. */
    static String words(String s) { return s.replaceAll("[\\u2500-\\u257F]", " ").replaceAll("\\s+", " ").trim(); }

    static String t(String lang, String key) { return words(I18n.t(lang, key)); }
    static String t(String lang, String key, Map<String, ?> values) { return words(I18n.t(lang, key, values)); }

    /** Waits until the page has all of these; false after ten seconds. */
    static boolean page(String... texts) throws Exception {
        String missing = "";
        for (int i = 0; i < 200 && broken == null; i++) {
            String w = words(screen());
            missing = "";
            for (String x : texts) if (!w.contains(x)) { missing = x; break; }
            if (missing.isEmpty()) {
                // The whole of it drawn before the next key.
                Thread.sleep(60);
                if (show) System.out.println(screen());
                return true;
            }
            Thread.sleep(50);
        }
        System.out.println("         not on the page: " + missing);
        return false;
    }

    static void key(KeyType... keys) { for (KeyType k : keys) terminal.addInput(new KeyStroke(k)); }
    static void key(char c) { terminal.addInput(new KeyStroke(c, false, false)); }

    static void open(String lang, boolean firstTime) throws Exception {
        terminal = new DefaultVirtualTerminal(new TerminalSize(COLUMNS, ROWS));
        TerminalScreen screen = new TerminalScreen(terminal);
        screen.startScreen();
        // As at the server's terminal: the language is the program's, no thread has its own.
        I18n.clearCurrent();
        ConsoleCommands.useConsoleLanguage(lang);
        menu = new Thread(() -> {
            try {
                new TerminalMenu(new MultiWindowTextGUI(screen, new DefaultWindowManager(), new EmptySpace())).run(firstTime);
            } catch (Throwable e) {
                broken = e;
            }
        }, "menu");
        menu.setDaemon(true);
        menu.start();
    }

    /** The way out: its button, one Tab after the list. */
    static void close(String what) throws Exception {
        key(KeyType.Tab, KeyType.Enter);
        menu.join(10_000);
        check(what + ": the button closes the menu", !menu.isAlive() && broken == null);
    }

    static void sql(String s) throws Exception {
        try (PreparedStatement p = Main.dbManager.get_connection().prepareStatement(s)) { p.executeUpdate(); }
    }

    static void installed(int nginx, int php, int mysql, int kafka) throws Exception {
        sql("UPDATE config SET nginx_installed = " + nginx + ", php_installed = " + php + ", mysql_installed = " + mysql + ", kafka_installed = " + kafka);
    }

    static final List<String> ENTRIES = List.of("time", "name", "install", "start", "kafka", "code", "check", "care", "language");

    /** The first page of now: whole, in order, and what is selected. */
    static void first(String lang, String what, TerminalMenu.Now now, String line, int selected, String... states) throws Exception {
        terminal = new DefaultVirtualTerminal(new TerminalSize(COLUMNS, ROWS));
        TerminalScreen s = new TerminalScreen(terminal);
        s.startScreen();
        int[] chosen = {-9};
        Thread t = new Thread(() -> {
            I18n.setCurrent(lang);
            chosen[0] = TerminalMenu.page(new MultiWindowTextGUI(s, new DefaultWindowManager(), new EmptySpace()), now, 0).show(new MultiWindowTextGUI(s, new DefaultWindowManager(), new EmptySpace()));
        }, "page");
        t.setDaemon(true);
        t.start();
        boolean there = page(t(lang, "console.exit"), t(lang, "console.menu.language"));
        String w = words(screen());
        int at = 0;
        List<String> lost = new ArrayList<>();
        for (int i = 0; i < ENTRIES.size(); i++) {
            String e = (i == 8 ? "L" : String.valueOf(i + 1)) + ") " + t(lang, "console.menu." + ENTRIES.get(i));
            int f = w.indexOf(e, at);
            if (f < 0) lost.add(e); else at = f;
        }
        check(lang + ", " + what + ": the nine entries, whole and in order " + (lost.isEmpty() ? "" : lost), there && lost.isEmpty());
        check(lang + ", " + what + ": \"" + line + "\"", w.contains(line));
        List<String> no = new ArrayList<>();
        for (int i = 0; i < states.length; i++) {
            String e = (i + 1) + ") " + t(lang, "console.menu." + ENTRIES.get(i)) + " " + states[i];
            if (!w.contains(e)) no.add(e);
        }
        check(lang + ", " + what + ": the states " + String.join(", ", states) + (no.isEmpty() ? "" : " NOT " + no), no.isEmpty());
        key(KeyType.Enter);
        t.join(10_000);
        check(lang + ", " + what + ": Enter alone opens number " + selected, chosen[0] == selected);
    }

    static void firstPages(String lang) throws Exception {
        System.out.println("\n== " + lang + ": the first page ==");
        String done = "\u2713 " + t(lang, "console.state.done"), todo = t(lang, "console.state.todo"), optional = t(lang, "console.state.optional"),
                on = "\u2713 " + t(lang, "console.state.on"), here = "\u2713 " + t(lang, "console.state.installed"), address = "https://web1.example.net:2096";
        first(lang, "a new server", new TerminalMenu.Now(false, false, false, false, false, false, false, 0, false, address, null),
                t(lang, "console.menu.next", Map.of("n", 1)), 1, todo, todo, todo, todo, optional);
        first(lang, "two steps done", new TerminalMenu.Now(true, true, false, false, false, false, false, 0, false, address, null),
                t(lang, "console.menu.next", Map.of("n", 3)), 3, done, done, todo, todo, optional);
        first(lang, "MySQL missing", new TerminalMenu.Now(true, true, true, true, false, false, false, 0, false, address, null),
                t(lang, "console.menu.next", Map.of("n", 3)), 3, done, done, todo, todo, optional);
        first(lang, "to be turned on", new TerminalMenu.Now(true, true, true, true, true, false, false, 0, false, address, null),
                t(lang, "console.menu.next", Map.of("n", 4)), 4, done, done, done, todo, optional);
        first(lang, "everything done", new TerminalMenu.Now(true, true, true, true, true, true, true, 0, false, address, null),
                t(lang, "console.menu.allDone", Map.of("address", address)), 7, done, done, done, on, here);
        first(lang, "an installation at work", new TerminalMenu.Now(true, true, true, false, false, false, false, 3, false, address, null),
                t(lang, "console.menu.working", Map.of("n", 3)), 3, done, done, t(lang, "console.state.working"), todo, optional);
        first(lang, "Kafka's at work", new TerminalMenu.Now(true, true, true, true, true, false, true, 5, false, address, null),
                t(lang, "console.menu.working", Map.of("n", 5)), 5, done, done, done, on, t(lang, "console.state.working"));
        first(lang, "an installation that failed", new TerminalMenu.Now(true, true, true, false, false, false, false, 0, true, address, null),
                t(lang, "console.menu.next", Map.of("n", 3)), 3, done, done, t(lang, "console.state.halfway"), todo, optional);
        String why = "the work part did not answer on /var/run/daemoxcp-web-work/work.sock within 60 seconds: see /var/log/daemoxcp-web-work.log";
        first(lang, "the work part down", new TerminalMenu.Now(true, true, true, true, true, true, true, 0, false, address, why), why, 7, done, done, done, on, here);
        first(lang, "the work part down, a very long reason", new TerminalMenu.Now(true, true, true, true, true, true, true, 0, false, address, "a reason that never ends ".repeat(40).trim()),
                " ...", 7, done, done, done, on, here);
    }

    /**
     * The texts, of the terminal and of the pages, that send to a number of this menu: the same number in both languages,
     * and one the menu has. Which number does what is in ENTRIES, and first() reads it on the page.
     */
    static void numbers() throws Exception {
        System.out.println("\n== The menu's numbers in the texts ==");
        java.util.regex.Pattern named = java.util.regex.Pattern.compile("(?i)(?:option|opzione)(?:s|i)? ([0-9]+)(?:(?:,| and| e| or| o) ([0-9]+))*");
        Map<String, org.json.JSONObject> all = new java.util.TreeMap<>();
        for (String l : List.of("en", "it")) all.put(l, new org.json.JSONObject(Files.readString(Path.of("src/main/resources/lang/" + l + ".json"))));
        List<String> wrong = new ArrayList<>();
        int found = 0;
        for (String k : new java.util.TreeSet<>(all.get("en").keySet())) {
            Map<String, List<String>> n = new java.util.TreeMap<>();
            for (var e : all.entrySet()) n.put(e.getKey(), named.matcher(e.getValue().optString(k)).results().flatMap(m -> java.util.regex.Pattern.compile("[0-9]+").matcher(m.group()).results())
                    .map(java.util.regex.MatchResult::group).sorted().toList());
            if (n.get("en").isEmpty() && n.get("it").isEmpty()) continue;
            found++;
            if (!n.get("en").equals(n.get("it")) || n.get("en").stream().anyMatch(x -> Integer.parseInt(x) < 1 || Integer.parseInt(x) >= ENTRIES.size())) wrong.add(k + " " + n);
        }
        check(found + " texts name an entry: the same in both languages, and one there is " + (wrong.isEmpty() ? "" : wrong), found > 10 && wrong.isEmpty());
    }

    /** The guides' table: a row for each number of this menu, named as the menu names it. */
    static void guides() throws Exception {
        System.out.println("\n== The guides' table ==");
        for (String lang : List.of("en", "it")) {
            String guide = Files.readString(Path.of(lang.equals("en") ? "README.md" : "README.it.md"));
            List<String> wrong = new ArrayList<>();
            for (int i = 0; i < ENTRIES.size() - 1; i++) {
                java.util.regex.Matcher row = java.util.regex.Pattern.compile("(?m)^\\| \\*\\*" + (i + 1) + "\\*\\* ([^|]+) \\|").matcher(guide);
                String entry = t(lang, "console.menu." + ENTRIES.get(i));
                if (!row.find() || !entry.startsWith(row.group(1))) wrong.add((i + 1) + ") " + entry);
            }
            check(lang + ": every number, with its name " + (wrong.isEmpty() ? "" : wrong), wrong.isEmpty());
        }
    }

    static void language() throws Exception {
        System.out.println("\n== The language ==");
        open("en", true);
        check("asked first, in both languages", page(t("en", "console.language.choose"), t("it", "console.language.choose"), t("en", "console.language.anytime"),
                t("it", "console.language.anytime"), "English", "Italiano"));
        // The languages in the panel's order, the one of now selected: Italian is the first.
        key(KeyType.ArrowUp, KeyType.Enter);
        check("the menu in the one chosen", page(t("it", "console.menu.steps"), t("it", "console.menu.language") + " Italiano"));
        check("  and kept", MenuChoices.get(MenuChoices.LANGUAGE).equals("it"));
        key('l');
        check("L asks again, with the one of now selected and first", page(t("it", "console.language.keys") + " / " + t("en", "console.language.keys")));
        key(KeyType.Escape);
        check("Esc: as it was", page(t("it", "console.menu.steps")));
        key('L');
        page(t("it", "console.language.choose"));
        key(KeyType.ArrowDown, KeyType.Enter);
        check("back to English", page(t("en", "console.menu.steps")) && MenuChoices.get(MenuChoices.LANGUAGE).equals("en"));
        close("then");
    }

    /** The questions: every page with its text and its buttons, and Enter alone where it must be a no. */
    static void pages(String lang) throws Exception {
        System.out.println("\n== " + lang + ": the pages ==");
        TerminalMenu.closes = () -> "";
        TerminalMenu.ipfw = () -> false;
        TerminalMenu.rules = () -> "/usr/local/etc/pf.conf";
        TerminalMenu.firewall = () -> org.daemoxcp.web.security.PfPolicy.Whose.NOBODYS;
        installed(0, 0, 0, 0);
        TerminalMenu.guardProgram = Path.of("no-such-program");
        open(lang, false);
        String menu1 = t(lang, "console.menu.steps");
        page(menu1);
        key('3');
        Map<String, String> v = Map.of("php", "8.4", "mysql", "8.4");
        check("the installation: all it puts, MySQL to take or leave, how long it takes, the buttons", page(t(lang, "console.setup.intro"),
                "[x] " + t(lang, "console.setup.what.nginx"), "[x] " + t(lang, "console.setup.what.php", v), "[x] " + t(lang, "console.setup.what.fail2ban"),
                "[x] " + t(lang, "console.setup.what.mysql", v), t(lang, "console.setup.mysqlChoice"), t(lang, "console.setup.time"), t(lang, "console.install"), t(lang, "console.back")));
        check("  and what fail2ban does to the firewall", page(t(lang, "console.setup.pf", Map.of("port", 2096))));
        key(' ');
        check("the space bar takes MySQL's mark off", page("[ ] " + t(lang, "console.setup.what.mysql", v)));
        key(' ');
        page("[x] " + t(lang, "console.setup.what.mysql", v));
        ServerSetup.nginxFolder = Path.of("somebodys-nginx").toAbsolutePath();
        Files.createDirectories(ServerSetup.nginxFolder);
        Files.writeString(ServerSetup.nginxFolder.resolve("nginx.conf"), "http { server { listen 80; server_name shop.example.net; } }\n");
        key(KeyType.Tab, KeyType.Enter);
        check("  an nginx somebody else configured: what stops answering, what stays, asked", page(t(lang, "console.setup.nginxOthers",
                Map.of("file", ServerSetup.nginxFolder.resolve("nginx.conf"))), t(lang, "console.no"), t(lang, "console.install")));
        key(KeyType.Enter);
        check("  Enter alone is a no", page(menu1) && org.daemoxcp.web.system.SetupState.read() == null);
        Files.delete(ServerSetup.nginxFolder.resolve("nginx.conf"));
        ServerSetup.mysqlFolder = Path.of("somebodys-mysql").toAbsolutePath();
        Files.createDirectories(ServerSetup.mysqlFolder);
        Files.writeString(ServerSetup.mysqlFolder.resolve("my.cnf"), "[mysqld]\nmax_connections = 77\n");
        key('3');
        page("[x] " + t(lang, "console.setup.what.mysql", v));
        key(KeyType.Tab, KeyType.Enter);
        check("  a my.cnf somebody else wrote: what takes its place, where the copy stays, asked", page(t(lang, "console.setup.mysqlOthers",
                Map.of("file", ServerSetup.mysqlFolder.resolve("my.cnf"))), t(lang, "console.no"), t(lang, "console.install")));
        key(KeyType.Enter);
        check("  Enter alone is a no", page(menu1) && org.daemoxcp.web.system.SetupState.read() == null);
        Files.delete(ServerSetup.mysqlFolder.resolve("my.cnf"));
        installed(1, 1, 1, 0);
        TerminalMenu.guardProgram = Path.of("no-such-program");
        key('3');
        check("fail2ban alone missing: it is what the page still marks", page("\u2713 " + t(lang, "console.setup.what.nginx"), "[x] " + t(lang, "console.setup.what.fail2ban"),
                "\u2713 " + t(lang, "console.setup.what.mysql", v)));
        key(KeyType.Escape);
        page(menu1);
        TerminalMenu.guardProgram = Path.of("/bin/sh");
        key('3');
        check("all installed: said, with where to install again", page(t(lang, "console.setup.allHere")));
        key(KeyType.Enter);
        page(menu1);
        key('4');
        check("without a name and an administrator: those first", page(t(lang, "console.start.noName"), t(lang, "console.start.nameFirst"), t(lang, "console.start.anyway")));
        key(KeyType.ArrowRight, KeyType.Enter);
        Map<String, Object> on = Map.of("service", "daemoxcp_web", "port", 2096, "ports", org.daemoxcp.web.security.PfPolicy.portsLetIn(), "file", "/usr/local/etc/pf.conf");
        check("the panel is not turned on before it is said what its start changes, and why", page(t(lang, "console.start.service", on), t(lang, "console.start.keeps"),
                t(lang, "console.start.keeps.pf", on), t(lang, "console.start.keeps.processes"), t(lang, "console.start.keeps.cron"), t(lang, "console.start.keeps.limits"),
                t(lang, "console.start.why"), t(lang, "console.start.never"), t(lang, "console.start.do"), t(lang, "console.back")));
        key(KeyType.Escape);
        page(menu1);
        TerminalMenu.closes = () -> "3000 (node), 51820 (kernel, udp)";
        key('4');
        page(t(lang, "console.start.anyway"));
        key(KeyType.ArrowRight, KeyType.Enter);
        check("  with programs of the administrator's that pf will close: which ones, and how to let one in", page(t(lang, "console.start.keeps.pf", on),
                "! " + t(lang, "console.setup.closes", Map.of("list", "3000 (node), 51820 (kernel, udp)"))));
        key(KeyType.Escape);
        page(menu1);
        TerminalMenu.guardProgram = Path.of("no-such-program");
        key('3');
        check("  the installation says it too", page(t(lang, "console.setup.pf", on), "! " + t(lang, "console.setup.closes", Map.of("list", "3000 (node), 51820 (kernel, udp)"))));
        key(KeyType.Escape);
        page(menu1);
        TerminalMenu.guardProgram = Path.of("/bin/sh");
        TerminalMenu.firewall = () -> org.daemoxcp.web.security.PfPolicy.Whose.OTHERS;
        TerminalMenu.ipfw = () -> true;
        key('4');
        page(t(lang, "console.start.anyway"));
        key(KeyType.ArrowRight, KeyType.Enter);
        check("  with ipfw: that it stays, what it must let in, nothing about closing", page(t(lang, "console.start.keeps.ipfw", on)) && !screen().contains("node"));
        key(KeyType.Escape);
        page(menu1);
        TerminalMenu.ipfw = () -> false;
        TerminalMenu.closes = () -> "";
        key('4');
        page(t(lang, "console.start.anyway"));
        key(KeyType.ArrowRight, KeyType.Enter);
        check("  with firewall rules of the administrator's: that they stay, and what they must let in", page(t(lang, "console.start.keeps.pfYours", on)));
        key(KeyType.Escape);
        page(menu1);
        TerminalMenu.guardProgram = Path.of("no-such-program");
        key('3');
        check("  the installation says it too", page(t(lang, "console.setup.pfYours", on)));
        key(KeyType.Escape);
        page(menu1);
        TerminalMenu.guardProgram = Path.of("/bin/sh");
        TerminalMenu.firewall = () -> org.daemoxcp.web.security.PfPolicy.Whose.NOBODYS;
        key('5');
        check("Kafka: what it is for, what it costs", page(t(lang, "console.kafka.what"), t(lang, "console.install")));
        key(KeyType.Enter);
        check("  Enter alone goes back", page(menu1));
        installed(1, 1, 1, 1);
        key('5');
        check("Kafka installed: what installing it again does", page(t(lang, "console.kafka.here"), t(lang, "console.reinstall")));
        key(KeyType.Enter);
        page(menu1);
        key('8');
        check("the maintenance: its three things", page(t(lang, "console.care.text"), "1) " + t(lang, "console.care.nginx") + " " + t(lang, "console.care.nginx.keeps"),
                "2) " + t(lang, "console.care.mysql") + " " + t(lang, "console.care.mysql.keeps"), "3) " + t(lang, "console.care.rootPassword")));
        for (int i = 1; i <= 3; i += 2) {
            key((char) ('0' + i));
            check("  " + i + ": says what it does, and asks", page(t(lang, i == 1 ? "console.care.nginx.ask" : "console.care.rootPassword.ask"), t(lang, "console.no"),
                    t(lang, i == 1 ? "console.reinstall" : "console.care.rootPassword.change")));
            key(KeyType.Enter);
            check("  Enter alone is a no", page(menu1) && !Files.exists(ServerSetup.LOG.resolveSibling("never")) && SetupState.read() == null);
            key('8');
            page(t(lang, "console.care.text"));
        }
        key(KeyType.Escape);
        page(menu1);
        close(lang);
    }

    static void installation(String lang) throws Exception {
        System.out.println("\n== " + lang + ": an installation ==");
        installed(0, 0, 0, 0);
        List<String> parts = List.of("base", "nginx", "php", "mysql", "fail2ban", "check");
        Map<String, String> v = Map.of("php", "8.4", "mysql", "8.4");
        SetupState.Run r = SetupState.begin(parts);
        AutoCloseable work = MenuFiles.atWork();
        r = MenuFiles.now(r, "base", State.DONE, "", "");
        r = MenuFiles.now(r, "nginx", State.RUNNING, "", "");
        open(lang, false);
        check("the menu opens on it: what is done, what is at work since when, what is left, that it goes on by itself, its log",
                page("\u2713 " + t(lang, "console.part.base"), "\u25b8 " + t(lang, "console.part.nginx"),
                        t(lang, "console.part.php", v), t(lang, "console.part.mysql", v), t(lang, "console.part.check"), t(lang, "console.setup.goesOn"),
                        t(lang, "console.setup.log", Map.of("log", ServerSetup.LOG))));
        r = MenuFiles.now(r, "nginx", State.DONE, "", "");
        r = MenuFiles.now(r, "php", State.RUNNING, "", "");
        check("the page follows it by itself", page("\u2713 " + t(lang, "console.part.nginx"), "\u25b8 " + t(lang, "console.part.php", v)));
        key(KeyType.Escape);
        check("Esc: back to the menu, which says that it is at work", page(t(lang, "console.menu.working", Map.of("n", 3))));
        key('3');
        page("\u25b8 " + t(lang, "console.part.php", v));
        String why = "pkg.FreeBSD.org does not answer.";
        r = MenuFiles.now(r, "php", State.FAILED, why, "Look at the network.");
        work.close();
        check("it fails: which part, what happened, what to do, that the rest stays", page("\u2717 " + t(lang, "console.part.php", v), t(lang, "console.setup.what"), why,
                t(lang, "console.setup.todo"), "Look at the network.", t(lang, "console.setup.stays", Map.of("part", t(lang, "console.part.php", v))),
                t(lang, "console.retry"), t(lang, "console.toMenu"), t(lang, "console.setup.choices")));
        key(KeyType.ArrowRight, KeyType.ArrowRight, KeyType.Enter);
        check("back to the choices", page(t(lang, "console.setup.mysqlChoice")));
        key(KeyType.Escape);
        check("the menu: to finish", page("3) " + t(lang, "console.menu.install") + " " + t(lang, "console.state.halfway")));
        close(lang);

        // More words than the screen has lines: they scroll, and the buttons are always there.
        MenuFiles.now(r, "php", State.FAILED, why, "One.\n".repeat(20) + "The last thing to do.");
        open(lang, false);
        page(t(lang, "console.menu.steps"));
        key('3');
        check("a page longer than the screen: its first lines, and the buttons", page(t(lang, "console.setup.what"), why, t(lang, "console.retry")) && !words(screen()).contains("The last thing to do."));
        key(KeyType.End);
        check("  End: its last ones", page("The last thing to do.", t(lang, "console.retry")));
        key(KeyType.Home, KeyType.ArrowRight, KeyType.Enter);
        check("  and the buttons work from there: to the menu", page(t(lang, "console.menu.steps")));
        close(lang);

        // A word longer than a line: an address in what pkg said.
        String address = "https://pkg.example.net/FreeBSD:15:aarch64/quarterly/" + "a".repeat(100) + "z:";
        MenuFiles.now(r, "php", State.FAILED, "pkg: " + address + " Connection refused", "Then.");
        open(lang, false);
        page(t(lang, "console.menu.steps"));
        key('3');
        page(t(lang, "console.setup.what"));
        check("an address longer than a line is all there", screen().replaceAll("[^A-Za-z0-9:/.-]", "").contains(address + "Connectionrefused"));
        key(KeyType.Escape);
        page(t(lang, "console.menu.steps"));
        close(lang);

        // Cut: neither over nor at work.
        r = SetupState.begin(parts);
        r = MenuFiles.now(r, "base", State.RUNNING, "", "");
        open(lang, false);
        page(t(lang, "console.menu.steps"));
        key('3');
        check("one that was cut is said so", page("\u2717 " + t(lang, "console.part.base"), t(lang, "console.setup.cut"), t(lang, "console.setup.cut.fix")));
        key(KeyType.Escape);
        page(t(lang, "console.menu.steps"));
        close(lang);
        MenuFiles.in(Path.of("menu-files-" + lang));
    }

    /** A panel nobody has signed in to: the code is of who has just installed it, and there is nobody to warn. */
    static void neverUsed(String lang) throws Exception {
        System.out.println("\n== " + lang + ": the first code of a new panel ==");
        installed(1, 1, 1, 0);
        List<String> mails = new ArrayList<>();
        LoginCodes.mailer = (to, m) -> mails.add(to);
        people(false);
        open(lang, false);
        page(t(lang, "console.menu.steps"));
        key('6');
        page(t(lang, "console.access.which"));
        key(KeyType.Enter);
        page(t(lang, "console.access.make"));
        key(KeyType.Enter);
        check("written in the log, no email, and why", page(t(lang, "console.access.logged"), t(lang, "console.access.first")) && mails.isEmpty());
        key(KeyType.Enter);
        page(t(lang, "console.menu.steps"));
        close(lang);
    }

    static void emergency(String lang) throws Exception {
        System.out.println("\n== " + lang + ": the emergency code ==");
        installed(1, 1, 1, 0);
        List<String> mails = new ArrayList<>();
        LoginCodes.mailer = (to, m) -> mails.add(to + "\n" + m.subject() + "\n" + m.text());
        open(lang, false);
        page(t(lang, "console.menu.steps"));
        key('6');
        check("which administrator", page(t(lang, "console.access.which"), "owner", "second"));
        key(KeyType.ArrowDown, KeyType.Enter);
        check("what it is, before it is made", page(t(lang, "console.access.ask", Map.of("name", "second")), t(lang, "console.access.make")));
        int before = count("SELECT count(*) FROM audit_log WHERE action = '" + EmergencyCode.ACTION + "'");
        key(KeyType.Enter);
        check("the code, how it is used, that it is written, that nobody could be told", page(t(lang, "console.access.for", Map.of("name", "second")), t(lang, "console.access.how"),
                t(lang, "console.access.logged"), t(lang, "console.access.noEmail", Map.of("name", "second"))));
        check("one line in the activity log", count("SELECT count(*) FROM audit_log WHERE action = '" + EmergencyCode.ACTION + "'") == before + 1);
        key(KeyType.Enter);
        page(t(lang, "console.menu.steps"));
        key('6');
        page(t(lang, "console.access.which"));
        key(KeyType.Enter);
        page(t(lang, "console.access.make"));
        key(KeyType.Enter);
        check("the first one has an email and the panel a mail server: told", page(t(lang, "console.access.told", Map.of("name", "owner"))));
        String s = words(screen());
        java.util.regex.Matcher code = java.util.regex.Pattern.compile("\\b\\d{4} \\d{4} \\d{4}\\b").matcher(s);
        boolean found = code.find();
        check("one email, to them, without the code in it", mails.size() == 1 && mails.get(0).startsWith("owner@example.net\n") && mails.get(0).contains("owner") && found
                && !mails.get(0).replace(" ", "").contains(code.group().replace(" ", "")));
        if (show && !mails.isEmpty()) System.out.println(mails.get(0));
        key(KeyType.Enter);
        page(t(lang, "console.menu.steps"));
        close(lang);
    }

    /** Two administrators, one with an email, and a mail server the panel sends through; {@code used}: one has signed in before. */
    static void people(boolean used) throws Exception {
        try (PreparedStatement p = org.daemoxcp.web.security.AuthDatabase.connection().prepareStatement("DELETE FROM panel_admin")) { p.executeUpdate(); }
        AuthStore.createAdmin("owner", "owner@example.net", "superadmin");
        AuthStore.createAdmin("second", null, "admin");
        if (used) try (PreparedStatement p = org.daemoxcp.web.security.AuthDatabase.connection().prepareStatement(
                "UPDATE panel_admin SET last_login = '2026-01-01 10:00:00' WHERE username = 'second'")) { p.executeUpdate(); }
        sql("CREATE TABLE IF NOT EXISTS settings (name TEXT PRIMARY KEY, value TEXT)");
        sql("INSERT OR REPLACE INTO settings (name, value) VALUES ('smtp_host', 'mail.example.net')");
    }

    static int count(String query) throws Exception {
        try (PreparedStatement p = Main.dbManager.get_connection().prepareStatement(query); var r = p.executeQuery()) { return r.next() ? r.getInt(1) : -1; }
    }

    public static void main(String[] args) throws Exception {
        show = args.length > 0;
        org.daemoxcp.web.system.FakeExchange.useTemporaryAuthLog();
        TestHooks.secretsIn(Path.of("config"));
        MenuFiles.in(Path.of("menu-files"));
        Main.dbManager = new DatabaseManager();
        Main.dbManager.create_tables();
        Main.dbManager.insert_data_default();
        Main.dbManager.ensureAuthTablesExist();
        AuthStore.migrate();

        numbers();
        guides();
        language();
        for (String lang : new String[]{"en", "it"}) {
            firstPages(lang);
            pages(lang);
            installation(lang);
        }
        for (String lang : new String[]{"en", "it"}) neverUsed(lang);
        people(true);
        for (String lang : new String[]{"en", "it"}) emergency(lang);
        if (broken != null) { broken.printStackTrace(System.out); failed++; }
        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
