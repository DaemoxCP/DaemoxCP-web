package org.daemoxcp.web;

import com.googlecode.lanterna.gui2.MultiWindowTextGUI;
import org.daemoxcp.web.gui.MenuPages;
import org.daemoxcp.web.gui.ModifyData;
import org.daemoxcp.web.gui.Page;
import org.daemoxcp.web.gui.Page.Look;
import org.daemoxcp.web.gui.TimePages;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.scripts.MysqlScript;
import org.daemoxcp.web.security.AuthStore;
import org.daemoxcp.web.security.EmergencyCode;
import org.daemoxcp.web.security.PemTls;
import org.daemoxcp.web.security.PfPolicy;
import org.daemoxcp.web.system.Fail2ban;
import org.daemoxcp.web.system.InstallCheck;
import org.daemoxcp.web.system.MenuChoices;
import org.daemoxcp.web.system.OutsideCheck;
import org.daemoxcp.web.system.PanelInfo;
import org.daemoxcp.web.system.PhpJails;
import org.daemoxcp.web.system.Product;
import org.daemoxcp.web.system.RcService;
import org.daemoxcp.web.system.ServiceStart;
import org.daemoxcp.web.system.SetupState;
import org.daemoxcp.web.system.SitesToJails;
import org.daemoxcp.web.system.TimeSetup;
import org.daemoxcp.web.system.WorkPart;
import org.daemoxcp.web.util.HostLiteral;
import org.daemoxcp.web.util.LastLine;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The menu of the server's terminal (the owner's draft of 27/12/2026): the installation in four steps, each with its
 * state, the next one already selected; below, what is needed once in a while; the language always at hand. What takes
 * minutes runs beside the menu (ServerSetup), which can be closed and opened again.
 */
final class TerminalMenu {

    private static final Logger LOGGER = Logger.getLogger(TerminalMenu.class.getName());

    static final int TIME = 1, NAME = 2, INSTALL = 3, START = 4, KAFKA = 5, CODE = 6, CHECK = 7, CARE = 8, LANGUAGE = 9;

    /** What the menu's first page says of the server; {@code working}: the entry whose installation is at work, or 0. */
    record Now(boolean time, boolean name, boolean nginx, boolean php, boolean mysql, boolean kafka, boolean on, int working, boolean halfway,
               String address, String workPart) {
        boolean installed() { return nginx && php && mysql && !halfway; }
        /** The first step still to do, or 0. */
        int next() { return !time ? TIME : !name ? NAME : !installed() ? INSTALL : !on ? START : 0; }
    }

    private final MultiWindowTextGUI gui;

    TerminalMenu(MultiWindowTextGUI gui) { this.gui = gui; }

    private static String tr(String key) { return I18n.tr(key); }
    private static String tr(String key, Map<String, ?> values) { return I18n.tr(key, values); }

    /** Until the way out is chosen. An installation that is at work is shown at once. */
    void run(boolean askLanguage) {
        if (askLanguage) language();
        TimePages.afterCut(gui);
        // An installation at work is what one came back for.
        Now atWork = look();
        if (atWork.working() != 0) open(atWork.working(), atWork);
        int last = 0;
        while (true) {
            Now now = look();
            int chosen = page(gui, now, last).show(gui);
            if (chosen == Page.BUTTON) return;
            if (chosen == Page.NOTHING) continue;
            // Back on the entry just left when there is no step to go on with.
            last = chosen;
            try {
                // As it is now: an installation may have ended while the menu was on the screen.
                open(chosen, look());
            } catch (RuntimeException e) {
                LOGGER.log(Level.WARNING, "The menu's entry " + chosen + " stopped", e);
                MenuPages.say(gui, tr("console.errorTitle"), tr("console.genericError", Map.of("error", String.valueOf(e.getMessage()))));
            }
        }
    }

    private void open(int entry, Now now) {
        switch (entry) {
            case TIME -> time();
            case NAME -> name(now);
            case INSTALL -> install(now);
            case START -> start(now);
            case KAFKA -> kafka(now);
            case CODE -> code();
            case CHECK -> check();
            case CARE -> care();
            default -> language();
        }
    }

    // ===================== The first page =====================

    /** From the panel's configuration and a few files: the page is drawn often. */
    static Now look() {
        boolean name = false, nginx = false, php = false, mysql = false, kafka = false;
        String address = "";
        try (ResultSet r = Main.dbManager.get_data_config()) {
            if (r.next()) {
                String host = r.getString("panel_ip");
                name = PemTls.dnsName(host) && !AuthStore.admins().isEmpty();
                nginx = r.getInt("nginx_installed") == 1;
                php = r.getInt("php_installed") == 1;
                mysql = r.getInt("mysql_installed") == 1 || MenuChoices.get(MenuChoices.MYSQL).equals("no");
                kafka = r.getInt("kafka_installed") == 1;
                address = "https://" + HostLiteral.forUrl(host) + ":" + r.getString("panel_port");
            }
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "What is installed is not known", e);
        }
        SetupState.Run last = SetupState.read();
        boolean ofKafka = last != null && last.parts().stream().anyMatch(p -> p.id().equals(ServerSetup.KAFKA));
        int working = !SetupState.running() ? 0 : ofKafka ? KAFKA : INSTALL;
        boolean halfway = working == 0 && last != null && last.failed() != null && !ofKafka;
        return new Now(TimeSetup.done(), name, nginx, php, mysql, kafka, ServiceStart.on(), working, halfway, address, WorkPart.menuReason());
    }

    static Page page(MultiWindowTextGUI gui, Now now, int last) {
        Page p = new Page(tr("console.menu.title", Map.of("product", Product.NAME, "version", PanelInfo.build().label()))).on(gui);
        int next = now.next();
        // The running panel's work part, when it could not start (ROOT-REDUCTION.md decision 3 (a)), with the reason.
        if (now.workPart() != null) p.few(tr("console.menu.workPartDown", Map.of("reason", now.workPart())), Look.BAD);
        else if (now.working() != 0) p.text(tr("console.menu.working", Map.of("n", now.working())));
        else p.text(next == 0 ? tr("console.menu.allDone", Map.of("address", now.address())) : tr("console.menu.next", Map.of("n", next)));
        p.gap().text(tr("console.menu.steps"), Look.STRONG);
        step(p, TIME, "console.menu.time", now.time(), next);
        step(p, NAME, "console.menu.name", now.name(), next);
        if (now.working() == INSTALL) p.entry(INSTALL, '3', tr("console.menu.install"), tr("console.state.working"), Look.NEXT);
        else if (now.halfway()) p.entry(INSTALL, '3', tr("console.menu.install"), tr("console.state.halfway"), Look.BAD);
        else step(p, INSTALL, "console.menu.install", now.installed(), next);
        p.entry(START, '4', tr("console.menu.start"), now.on() ? Page.done(tr("console.state.on")) : tr("console.state.todo"), now.on() ? Look.DONE : next == START ? Look.NEXT : Look.PLAIN);
        p.gap().text(tr("console.menu.needed"), Look.STRONG);
        if (now.working() == KAFKA) p.entry(KAFKA, '5', tr("console.menu.kafka"), tr("console.state.working"), Look.NEXT);
        else p.entry(KAFKA, '5', tr("console.menu.kafka"), now.kafka() ? Page.done(tr("console.state.installed")) : tr("console.state.optional"), now.kafka() ? Look.DONE : Look.PLAIN);
        p.entry(CODE, '6', tr("console.menu.code"), "", Look.PLAIN);
        p.entry(CHECK, '7', tr("console.menu.check"), "", Look.PLAIN);
        p.entry(CARE, '8', tr("console.menu.care"), "", Look.PLAIN);
        p.entry(LANGUAGE, 'L', tr("console.menu.language"), I18n.nativeName(I18n.current()), Look.STRONG);
        p.open(now.working() != 0 ? now.working() : next != 0 ? next : last != 0 ? last : CHECK);
        // With the warning, its four lines take the hint's place: every entry stays on 80 x 24.
        return now.workPart() == null ? p.buttons(tr("console.exit")).hint(tr("console.menu.hint")) : p.buttons(tr("console.exit"));
    }

    private static void step(Page p, int n, String key, boolean done, int next) {
        p.entry(n, (char) ('0' + n), tr(key), done ? Page.done(tr("console.state.done")) : tr("console.state.todo"), done ? Look.DONE : n == next ? Look.NEXT : Look.PLAIN);
    }

    private void language() {
        String chosen = MenuPages.language(gui, Product.NAME, I18n.current());
        ConsoleCommands.useConsoleLanguage(chosen);
        MenuChoices.set(MenuChoices.LANGUAGE, chosen);
    }

    // ===================== 1. Time zone, clock and DNS =====================

    private void time() {
        if (TimePages.open(gui, tr("console.menu.time"), !MenuChoices.get(MenuChoices.TIME).equals("done"))) MenuChoices.set(MenuChoices.TIME, "done");
    }

    // ===================== 2. The panel's name, certificate and administrator =====================

    private void name(Now now) {
        String before = ModifyData.saved();
        new ModifyData(Main.dbManager).open(gui);
        // The running panel reads them at its start only.
        if (!now.on() || before.equals(ModifyData.saved())) return;
        if (new Page(tr("console.menu.name")).on(gui).gap().text(tr("console.name.restart")).gap().buttons(tr("console.start.restart"), tr("console.later")).show(gui) == Page.BUTTON)
            turnedOn(true);
    }

    // ===================== 3. The web server =====================

    /** The versions this installation puts, for the texts that name them. */
    private static Map<String, String> versions() {
        String php = PhpJails.defaultVersion();
        return Map.of("php", php.isEmpty() ? SitesToJails.FRESH_DEFAULT : php, "mysql", MysqlScript.VERSION);
    }

    /** What a page of the installation shows. */
    private static final MenuPages.Setup SETUP = new MenuPages.Setup() {
        @Override public String name(String part) { return tr("console.part." + part, versions()); }
        @Override public int minutes(String part) { return ServerSetup.MINUTES.getOrDefault(part, 0); }
        @Override public String lastLine(int width) { return LastLine.of(ServerSetup.LOG, width); }
        @Override public String log() { return ServerSetup.LOG.toString(); }
        @Override public String stays(String part) { return tr("console.setup.stays", Map.of("part", name(part))); }
        @Override public String again(List<String> left) { return ServerSetup.start(left); }
    };

    /** These parts installed, and their page until it is left. */
    private MenuPages.Left setup(String title, boolean choices, String... parts) {
        String why = MenuPages.wait(gui, title, tr("console.setup.starting"), say -> ServerSetup.start(List.of(parts)));
        if (why == null) return MenuPages.follow(gui, title, SETUP, choices);
        MenuPages.say(gui, title, why);
        return MenuPages.Left.MENU;
    }

    /** fail2ban's program: on the server or not. The tests have their own. */
    static Path guardProgram = Path.of(Fail2ban.CLIENT);

    private void install(Now now) {
        String title = tr("console.setup.title");
        if (now.working() != 0 || now.halfway()) {
            if (MenuPages.follow(gui, title, SETUP, now.working() != KAFKA) != MenuPages.Left.CHOICES) return;
            now = look();
        }
        while (choices(title, now) == MenuPages.Left.CHOICES) now = look();
    }

    /** The page where one sees what is about to be installed, and leaves MySQL out if it is not wanted. */
    private MenuPages.Left choices(String title, Now now) {
        boolean mysql = now.mysql() && !MenuChoices.get(MenuChoices.MYSQL).equals("no");
        boolean guard = Files.isExecutable(guardProgram);
        if (now.nginx() && now.php() && guard && mysql && !now.halfway()) {
            MenuPages.say(gui, title, tr("console.setup.allHere"));
            return MenuPages.Left.MENU;
        }
        Page p = new Page(title).on(gui).text(tr("console.setup.intro")).gap();
        for (String part : List.of(ServerSetup.NGINX, ServerSetup.PHP, ServerSetup.FAIL2BAN)) {
            boolean here = part.equals(ServerSetup.NGINX) ? now.nginx() : part.equals(ServerSetup.PHP) ? now.php() : guard;
            p.line((here ? "  \u2713 " : "  [x] ") + tr("console.setup.what." + part, versions()), here ? Look.DONE : Look.PLAIN, here ? tr("console.state.installed") : "", Look.DONE);
        }
        if (mysql) p.line("  \u2713 " + tr("console.setup.what.mysql", versions()), Look.DONE, tr("console.state.installed"), Look.DONE);
        else p.tick(1, tr("console.setup.what.mysql", versions()), true).gap().text(tr("console.setup.mysqlChoice"));
        p.gap().text(tr("console.setup.time"));
        // What fail2ban does to the firewall, while it is still to be installed.
        PfPolicy.Whose whose = guard ? PfPolicy.Whose.PANELS : firewall.get();
        Map<String, Object> v = Map.of("port", ServiceStart.configured(), "list", whose == PfPolicy.Whose.NOBODYS ? closes.get() : "", "file", rules.get());
        if (whose != PfPolicy.Whose.PANELS) p.gap().text(tr(whose == PfPolicy.Whose.NOBODYS ? "console.setup.pf" : ipfw.getAsBoolean() ? "console.setup.ipfw" : "console.setup.pfYours", v));
        if (!v.get("list").equals("")) p.gap().text("! " + tr("console.setup.closes", v));
        p.gap().buttons(tr("console.install"), tr("console.back"));
        if (p.show(gui) != Page.BUTTON || !packagedBaseAccepted(title)) return MenuPages.Left.MENU;
        if (!now.nginx() && ServerSetup.nginxOfOthers()
                && !MenuPages.ask(gui, title, tr("console.setup.nginxOthers", Map.of("file", ServerSetup.nginxFolder.resolve("nginx.conf"))), tr("console.install")))
            return MenuPages.Left.MENU;
        if (!mysql && p.ticked(1) && ServerSetup.mysqlOfOthers()
                && !MenuPages.ask(gui, title, tr("console.setup.mysqlOthers", Map.of("file", ServerSetup.mysqlFolder.resolve("my.cnf"))), tr("console.install")))
            return MenuPages.Left.MENU;
        List<String> parts = new ArrayList<>();
        parts.add(now.nginx() && now.php() ? ServerSetup.LOOK : ServerSetup.BASE);
        if (!now.nginx()) parts.add(ServerSetup.NGINX);
        if (!now.php()) parts.add(ServerSetup.PHP);
        if (!mysql && p.ticked(1)) parts.add(ServerSetup.MYSQL);
        if (!now.nginx() || !now.php() || !guard) parts.add(ServerSetup.FAIL2BAN);
        parts.add(ServerSetup.CHECK);
        if (!mysql) MenuChoices.set(MenuChoices.MYSQL, p.ticked(1) ? "yes" : "no");
        return setup(title, true, parts.toArray(new String[0]));
    }

    /** A base system made of packages: it works, but not FreeBSD's updates from the panel. Said once, before the first installation. */
    private boolean packagedBaseAccepted(String title) {
        String warning = MenuPages.wait(gui, title, tr("console.stop.looking"), say -> InstallCheck.packagedBaseWarning());
        return warning == null || MenuPages.ask(gui, title, warning, tr("console.guide.goOn"));
    }

    // ===================== 4. The panel on =====================

    /** Whose the server's firewall rules are; the tests have their own answer. */
    static java.util.function.Supplier<PfPolicy.Whose> firewall = PfPolicy::whose;
    /** What pf, turned on, keeps the network from reaching; whether the server's firewall is ipfw. The tests have their own. */
    static java.util.function.Supplier<String> closes = PfPolicy::closes;
    static java.util.function.BooleanSupplier ipfw = org.daemoxcp.web.system.InTheWay::ipfw;
    /** The file pf reads its rules from; the tests have their own. */
    static java.util.function.Supplier<String> rules = org.daemoxcp.web.system.InTheWay::rulesFile;

    /** Before the panel is turned on: what its start changes on the server, and why. */
    private boolean goesOn(String title) {
        Map<String, Object> v = Map.of("service", RcService.SERVICE_NAME, "port", ServiceStart.configured(), "ports", PfPolicy.portsLetIn(), "file", rules.get());
        PfPolicy.Whose whose = firewall.get();
        String closed = whose == PfPolicy.Whose.NOBODYS ? closes.get() : "";
        Page p = new Page(title).on(gui).text(tr("console.start.service", v)).gap().text(tr("console.start.keeps"))
                .text("  - " + tr(whose != PfPolicy.Whose.OTHERS ? "console.start.keeps.pf" : ipfw.getAsBoolean() ? "console.start.keeps.ipfw" : "console.start.keeps.pfYours", v));
        if (!closed.isEmpty()) p.text("  ! " + tr("console.setup.closes", Map.of("list", closed)));
        return p.text("  - " + tr("console.start.keeps.processes")).text("  - " + tr("console.start.keeps.cron")).text("  - " + tr("console.start.keeps.limits"))
                .gap().text(tr("console.start.why")).gap().text(tr("console.start.never")).gap()
                .buttons(tr("console.start.do"), tr("console.back")).show(gui) == Page.BUTTON;
    }

    private void start(Now now) {
        String title = tr("console.start.title");
        if (!now.on()) {
            if (!now.name() && new Page(title).on(gui).gap().text(tr("console.start.noName")).gap().buttons(tr("console.start.nameFirst"), tr("console.start.anyway")).show(gui) != Page.BUTTON + 1) {
                name(now);
                return;
            }
            if (goesOn(title)) turnedOn(false);
            return;
        }
        int c = new Page(title).on(gui).gap().line("  \u2713 " + tr("console.start.isOn"), Look.DONE, "", Look.PLAIN).gap().text(tr("console.start.address", Map.of("address", now.address())))
                .text(tr("console.start.command", Map.of("service", RcService.SERVICE_NAME))).gap().buttons(tr("console.back"), tr("console.start.restart"), tr("console.start.off")).show(gui);
        if (c == Page.BUTTON + 1) turnedOn(true);
        else if (c == Page.BUTTON + 2 && MenuPages.ask(gui, title, tr("console.start.offAsk"), tr("console.start.off"))) {
            String why = MenuPages.wait(gui, title, tr("console.start.stopping"), say -> ServiceStart.off());
            MenuPages.say(gui, title, why == null ? tr("console.start.isOff") : why);
        }
    }

    /** The panel started as FreeBSD's service, looked at from outside, and the code for the first sign-in. */
    private void turnedOn(boolean again) {
        String title = tr("console.start.title");
        OutsideCheck.Result[] outside = {null};
        String why = MenuPages.wait(gui, title, tr("console.start.starting"), say -> {
            String not = ServiceStart.on(again);
            if (not != null) return not;
            say.accept(tr("console.start.outside"));
            outside[0] = ServiceStart.outside();
            return null;
        });
        if (why != null) {
            new Page(title).on(gui).gap().line("  \u2717 " + tr("console.start.notOn"), Look.BAD, "", Look.PLAIN).gap().text(why).gap().buttons(tr("console.toMenu")).show(gui);
            return;
        }
        Now now = look();
        Page p = new Page(title).on(gui).gap().line("  \u2713 " + tr("console.start.isOn"), Look.DONE, "", Look.PLAIN);
        if (ServiceStart.atBoot()) p.line("  \u2713 " + tr("console.start.atBoot"), Look.DONE, "", Look.PLAIN);
        OutsideCheck.Result r = outside[0];
        if (r != null && r.state() == OutsideCheck.State.OK) p.text("  \u2713 " + r.text(), Look.DONE);
        else if (r != null) p.text("  ! " + r.text(), Look.BAD).text("    " + r.fix());
        List<AuthStore.Admin> noPasskey = AuthStore.admins().stream().filter(a -> AuthStore.passkeysOf(a.id()).isEmpty()).toList();
        p.gap().text(tr("console.start.browser"), Look.STRONG).text(tr("console.start.open", Map.of("address", now.address())));
        if (noPasskey.isEmpty()) p.text(tr("console.start.passkey"));
        else {
            EmergencyCode.Given g = EmergencyCode.make(noPasskey.get(0));
            p.text(tr("console.start.code")).text("     " + g.code(), Look.STRONG).text(tr("console.start.register")).gap().text(tr("console.start.codeOnce"));
        }
        p.gap().buttons(tr("console.finished")).show(gui);
    }

    // ===================== When it is needed =====================

    private void kafka(Now now) {
        String title = tr("console.menu.kafka");
        SetupState.Run r = SetupState.read();
        if (now.working() != 0 || r != null && r.failed() != null && r.parts().stream().anyMatch(p -> p.id().equals(ServerSetup.KAFKA))) {
            MenuPages.follow(gui, title, SETUP, false);
            return;
        }
        // This installation would be written over that one, and what it still had to install would be forgotten.
        if (now.halfway()) {
            MenuPages.say(gui, title, tr("console.kafka.first"));
            install(now);
            return;
        }
        // Again too: the Debezium that goes with a Kafka that pkg took to another version.
        if (new Page(title).on(gui).gap().text(tr(now.kafka() ? "console.kafka.here" : "console.kafka.what")).gap()
                .buttons(tr("console.back"), tr(now.kafka() ? "console.reinstall" : "console.install")).show(gui) == Page.BUTTON + 1)
            setup(title, false, ServerSetup.LOOK, ServerSetup.KAFKA);
    }

    private void code() {
        String title = tr("console.menu.code");
        List<AuthStore.Admin> admins = AuthStore.admins();
        if (admins.isEmpty()) {
            MenuPages.say(gui, title, tr("console.access.noAdmin"));
            return;
        }
        String chosen = MenuPages.choose(gui, title, tr("console.access.which"), admins.stream().map(AuthStore.Admin::username).toList());
        if (chosen == null) return;
        AuthStore.Admin a = admins.stream().filter(x -> x.username().equals(chosen)).findFirst().orElseThrow();
        if (new Page(title).on(gui).gap().text(tr("console.access.ask", Map.of("name", chosen))).gap().buttons(tr("console.access.make"), tr("console.back")).show(gui) != Page.BUTTON) return;
        EmergencyCode.Given g = MenuPages.wait(gui, title, tr("console.access.making"), say -> EmergencyCode.make(a));
        new Page(title).on(gui).gap().text(tr("console.access.for", Map.of("name", g.username()))).gap().text("  " + g.code(), Look.STRONG).gap()
                .text(tr("console.access.how")).gap().text(ConsoleCommands.noticeText(g)).gap().buttons(tr("console.finished")).show(gui);
    }

    /** The installation looked at from beginning to end: what is wrong first in the eye, each with what to do. */
    private void check() {
        String title = tr("console.menu.check");
        List<InstallCheck.Item> items = MenuPages.wait(gui, title, tr("console.check.reading"), say -> InstallCheck.all());
        Page p = new Page(title).on(gui).text(InstallCheck.summary(items), Look.STRONG).gap();
        for (InstallCheck.Item i : items) {
            boolean ok = i.state() == OutsideCheck.State.OK, wrong = i.state() == OutsideCheck.State.WRONG;
            p.text((ok ? "\u2713 " : wrong ? "\u2717 " : "! ") + i.title() + (ok ? "" : " - " + tr(wrong ? "console.check.wrong" : "console.check.look")), ok ? Look.DONE : wrong ? Look.BAD : Look.STRONG);
            p.text("  " + i.text());
            if (!i.fix().isEmpty()) p.text("  " + i.fix());
        }
        p.buttons(tr("console.back")).hint(tr("console.check.hint")).show(gui);
    }

    private void care() {
        String title = tr("console.care.title");
        int c = new Page(title).on(gui).text(tr("console.care.text")).gap().entry(1, '1', tr("console.care.nginx"), tr("console.care.nginx.keeps"), Look.PLAIN)
                .entry(2, '2', tr("console.care.mysql"), tr("console.care.mysql.keeps"), Look.PLAIN).entry(3, '3', tr("console.care.rootPassword"), "", Look.PLAIN).gap()
                .buttons(tr("console.back")).show(gui);
        if (c == 1 && MenuPages.ask(gui, tr("console.care.nginx"), tr("console.care.nginx.ask"), tr("console.reinstall")) && packagedBaseAccepted(title))
            setup(tr("console.care.nginx"), false, ServerSetup.BASE, ServerSetup.NGINX, ServerSetup.PHP, ServerSetup.FAIL2BAN, ServerSetup.CHECK);
        if (c == 2 && MenuPages.ask(gui, tr("console.care.mysql"), ConsoleCommands.mysqlQuestion(), tr("console.reinstall"))) {
            MenuChoices.set(MenuChoices.MYSQL, "yes");
            setup(tr("console.care.mysql"), false, ServerSetup.LOOK, ServerSetup.MYSQL_AGAIN, ServerSetup.CHECK);
        }
        if (c == 3 && MenuPages.ask(gui, tr("console.care.rootPassword"), tr("console.care.rootPassword.ask"), tr("console.care.rootPassword.change"))) ConsoleCommands.changeRootPassword(Main.dbManager, gui);
    }
}
