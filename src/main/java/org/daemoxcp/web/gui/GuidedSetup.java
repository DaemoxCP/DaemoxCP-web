package org.daemoxcp.web.gui;

import com.googlecode.lanterna.TerminalSize;
import com.googlecode.lanterna.gui2.*;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.security.PemTls;
import org.daemoxcp.web.system.OutsideCheck;
import org.daemoxcp.web.system.Product;
import org.daemoxcp.web.system.VirtualHost;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Menu option 2 one question at a time: the panel's name, its certificate, the key, the administrator. Each answer is
 * checked before the next question, with what to do about it: the name in the DNS and through Cloudflare, the
 * certificate for that name, the key that belongs to it. Asked for by the owner (23/12/2026): the installation must be
 * understood by whoever does it for the first time, and must say what went wrong while it can still be put right.
 *
 * <p>The windows fit in a terminal of 80 x 24. What is saved goes through {@link ModifyData}: the same checks, the same
 * summary, the same way of saving as the whole form.
 */
final class GuidedSetup {

    /** Where a step leads. */
    enum Go { NEXT, BACK, CANCEL }

    private final MultiWindowTextGUI gui;
    private final ModifyData form;
    private String name, certificate = "", key = "", username, email;

    /** What the DNS says about a name; the tests put their own. */
    static volatile java.util.function.BiFunction<String, Integer, OutsideCheck.Result> lookUp = OutsideCheck::beforeAsking;

    GuidedSetup(MultiWindowTextGUI gui, ModifyData form) {
        this.gui = gui;
        this.form = form;
        String now = form.value(ModifyData.Field.HOST);
        // What the panel is known as before anyone names it (127.0.0.1) is not an answer to propose.
        this.name = PemTls.dnsName(now) ? now : "";
        this.username = form.value(ModifyData.Field.USERNAME);
        this.email = form.value(ModifyData.Field.EMAIL);
        this.certificate = form.value(ModifyData.Field.CERTIFICATE);
        this.key = form.value(ModifyData.Field.KEY);
    }

    void run() {
        int step = 1;
        while (true) {
            Go go = switch (step) {
                case 1 -> askName();
                case 2 -> askCertificate();
                case 3 -> askKey();
                default -> askWho();
            };
            if (go == Go.CANCEL) return;
            if (go == Go.BACK) {
                // The key is asked only with a certificate.
                step = step == 4 && certificate.isBlank() ? 2 : Math.max(1, step - 1);
                continue;
            }
            if (step == 2 && certificate.isBlank()) { key = ""; step = 4; continue; }
            if (step < 4) { step++; continue; }
            if (form.saveFromGuide(gui, name, certificate, key, username, email)) {
                new Welcome(I18n.tr("console.savedTitle"), I18n.tr("console.guide.saved", Map.of("service", Product.ID))).show(gui);
                return;
            }
        }
    }

    // ===================== The four questions =====================

    private Go askName() {
        while (true) {
            Asked a = ask("console.guide.name.title", I18n.tr("console.guide.name.text"), false, false, name);
            if (a.go() != Go.NEXT) return a.go();
            name = a.values().get(0).toLowerCase(Locale.ROOT);
            String problem = nameProblem(name, VirtualHost.inventoryRead());
            if (problem != null) { say("console.guide.name.title", problem); continue; }
            Go go = lookedUp();
            if (go != null) return go;
        }
    }

    /** What is wrong with a panel's name before looking in the DNS, or null. Pure. */
    static String nameProblem(String name, List<String> sites) {
        if (!PemTls.dnsName(name)) return I18n.tr("console.guide.name.notName", Map.of("name", name));
        if (sites != null && sites.contains(name)) return I18n.tr("console.guide.name.aSite", Map.of("name", name));
        return null;
    }

    /** The name in the DNS: NEXT when it is right or accepted as it is, null to ask it again. */
    private Go lookedUp() {
        int port;
        try {
            port = Integer.parseInt(form.value(ModifyData.Field.PORT).strip());
        } catch (NumberFormatException e) {
            port = 2096;
        }
        while (true) {
            OutsideCheck.Result r = waiting("console.guide.name.looking", port);
            if (r == null || r.answer() == OutsideCheck.Answer.NOT_YET) return Go.NEXT;
            int answer = choose("console.guide.name.title", r.text() + "\n\n" + r.fix(),
                    I18n.tr("console.guide.again"), I18n.tr("console.guide.back"), I18n.tr("console.guide.goOn"));
            if (answer == 2) return Go.NEXT;
            if (answer != 0) return null;
        }
    }

    /** The DNS asked with a window that says so: without an answer it can take some seconds. */
    private OutsideCheck.Result waiting(String text, int port) {
        BasicWindow w = new BasicWindow(I18n.tr("console.guide.name.title"));
        w.setComponent(new Label(I18n.tr(text)));
        w.setHints(Arrays.asList(Window.Hint.CENTERED));
        gui.addWindow(w);
        try {
            gui.updateScreen();
            return lookUp.apply(name, port);
        } catch (java.io.IOException e) {
            return null;
        } finally {
            w.close();
        }
    }

    private Go askCertificate() {
        while (true) {
            Asked a = ask("console.guide.cert.title", I18n.tr("console.guide.cert.text", Map.of("name", name)), true, false, certificate);
            if (a.go() != Go.NEXT) return a.go();
            certificate = a.values().get(0).strip();
            String problem = certificateProblem(name, certificate, java.time.Instant.now());
            if (problem == null) return Go.NEXT;
            say("console.guide.cert.title", problem);
        }
    }

    /** What is wrong with the certificate by itself, before its key: null when it is right, or empty. */
    static String certificateProblem(String name, String typed, java.time.Instant now) {
        if (typed.isEmpty()) return null;
        String pem;
        try {
            pem = PemTls.isPath(typed) ? PemTls.readFile(java.nio.file.Path.of(typed)) : typed;
        } catch (java.io.IOException | java.nio.file.InvalidPathException e) {
            return e.getMessage();
        }
        if (pem.contains("PRIVATE KEY-----") && !pem.contains("BEGIN CERTIFICATE-----")) return I18n.tr("console.guide.cert.isKey");
        List<String> errors = PemTls.certificateErrors(name, pem, now);
        return errors.isEmpty() ? null : String.join("\n", errors);
    }

    private Go askKey() {
        while (true) {
            Asked a = ask("console.guide.key.title", I18n.tr("console.guide.key.text"), true, false, key);
            if (a.go() != Go.NEXT) return a.go();
            key = a.values().get(0).strip();
            String problem = keyProblem(name, certificate, key, java.time.Instant.now());
            if (problem == null) return Go.NEXT;
            say("console.guide.key.title", problem);
        }
    }

    /** What is wrong with the key for this certificate, or null. */
    static String keyProblem(String name, String certificate, String typed, java.time.Instant now) {
        if (typed.isEmpty()) return I18n.tr("console.guide.key.empty");
        try {
            String pem = PemTls.isPath(typed) ? PemTls.readFile(java.nio.file.Path.of(typed)) : typed;
            if (pem.contains("BEGIN CERTIFICATE-----") && !pem.contains("PRIVATE KEY-----")) return I18n.tr("console.guide.key.isCert");
            String cert = PemTls.isPath(certificate) ? PemTls.readFile(java.nio.file.Path.of(certificate)) : certificate;
            List<String> errors = PemTls.check(name, cert, pem, "", now).errors();
            return errors.isEmpty() ? null : String.join("\n", errors);
        } catch (java.io.IOException | java.nio.file.InvalidPathException e) {
            return e.getMessage();
        }
    }

    private Go askWho() {
        while (true) {
            Asked a = ask("console.guide.who.title", I18n.tr("console.guide.who.text"), false, true, username, email);
            if (a.go() != Go.NEXT) return a.go();
            username = a.values().get(0);
            email = a.values().get(1);
            List<String> problems = whoProblems(username, email);
            if (problems.isEmpty()) return Go.NEXT;
            say("console.guide.who.title", String.join("\n", problems));
        }
    }

    /** What is wrong with the user name and the email, with the whole form's own rules and words. Pure. */
    static List<String> whoProblems(String username, String email) {
        return ModifyData.problems(new ModifyData.Typed("2096", "web1.example.net", "p", username, email, "", "", "", ""));
    }

    // ===================== The windows =====================

    /** The answer to a question: where to go, and what was typed. */
    private record Asked(Go go, List<String> values) {}

    /**
     * A window with its text, one field (of several lines for a PEM) or two with their names, and Back, Next, Cancel.
     * Enter in a field of one line goes to Next's button; Esc cancels.
     */
    private Asked ask(String title, String text, boolean pem, boolean who, String... values) {
        TerminalSize screen = gui.getScreen().getTerminalSize();
        int width = Welcome.width(screen.getColumns());
        Asked[] answer = {new Asked(Go.CANCEL, List.of())};
        BasicWindow w = new BasicWindow(I18n.tr(title));
        Panel p = new Panel(new LinearLayout(Direction.VERTICAL));
        String shown = Welcome.wrap(text, width);
        p.addComponent(new Label(shown));
        p.addComponent(new EmptySpace(new TerminalSize(1, 1)));
        // What is left of the screen under the text, for a PEM: at least three lines, at most eight.
        int lines = pem ? Math.max(3, Math.min(8, screen.getRows() - shown.split("\n", -1).length - 7)) : 1;
        TextBox[] boxes = new TextBox[values.length];
        for (int i = 0; i < values.length; i++) {
            boxes[i] = new TextBox(new TerminalSize(width - 2, lines), values[i] == null ? "" : values[i],
                    pem ? TextBox.Style.MULTI_LINE : TextBox.Style.SINGLE_LINE);
            if (who) p.addComponent(new Label(I18n.tr(i == 0 ? "console.guide.who.name" : "console.guide.who.email")));
            else if (!pem) boxes[i].setValidationPattern(Pattern.compile("[a-zA-Z0-9.:\\[\\]/-]*"));
            p.addComponent(boxes[i]);
        }
        p.addComponent(new EmptySpace(new TerminalSize(1, 1)));
        Panel buttons = new Panel(new LinearLayout(Direction.HORIZONTAL));
        java.util.function.Consumer<Go> done = go -> {
            answer[0] = new Asked(go, Arrays.stream(boxes).map(TextBox::getText).toList());
            w.close();
        };
        buttons.addComponent(new Button(I18n.tr("console.guide.next"), () -> done.accept(Go.NEXT)));
        if (!title.equals("console.guide.name.title")) buttons.addComponent(new Button(I18n.tr("console.guide.back"), () -> done.accept(Go.BACK)));
        if (pem) buttons.addComponent(new Button(I18n.tr("console.clear"), () -> { boxes[0].setText(""); boxes[0].takeFocus(); }));
        buttons.addComponent(new Button(I18n.tr("console.cancel"), () -> done.accept(Go.CANCEL)));
        p.addComponent(buttons);
        w.setComponent(p);
        w.setHints(Arrays.asList(Window.Hint.CENTERED));
        w.setCloseWindowWithEscape(true);
        gui.addWindowAndWait(w);
        return answer[0];
    }

    private void say(String title, String text) {
        new Welcome(I18n.tr(title), text).show(gui);
    }

    /** A text and its buttons, the first one selected: which was pressed, -1 for Esc. */
    private int choose(String title, String text, String... labels) {
        return choose(gui, I18n.tr(title), text, labels);
    }

    static int choose(MultiWindowTextGUI gui, String title, String text, String... labels) {
        int[] answer = {-1};
        BasicWindow w = new BasicWindow(title);
        Panel p = new Panel(new LinearLayout(Direction.VERTICAL));
        p.addComponent(new Label(Welcome.wrap(text, Welcome.width(gui.getScreen().getTerminalSize().getColumns()))));
        p.addComponent(new EmptySpace(new TerminalSize(1, 1)));
        for (int i = 0; i < labels.length; i++) {
            int n = i;
            p.addComponent(new Button(labels[i], () -> { answer[0] = n; w.close(); }));
        }
        w.setComponent(p);
        w.setHints(Arrays.asList(Window.Hint.CENTERED));
        w.setCloseWindowWithEscape(true);
        gui.addWindowAndWait(w);
        return answer[0];
    }
}
