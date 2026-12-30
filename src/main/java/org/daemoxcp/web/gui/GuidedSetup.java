package org.daemoxcp.web.gui;

import com.googlecode.lanterna.gui2.MultiWindowTextGUI;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.security.PemTls;
import org.daemoxcp.web.system.OutsideCheck;
import org.daemoxcp.web.system.Product;
import org.daemoxcp.web.system.VirtualHost;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

/**
 * Menu option 2 one question at a time: the panel's name, its certificate, the key, the administrator. Each answer is
 * checked before the next question, with what to do about it: the name in the DNS and through Cloudflare, the
 * certificate for that name, the key that belongs to it. Asked for by the owner (23/12/2026): the installation must be
 * understood by whoever does it for the first time, and must say what went wrong while it can still be put right.
 *
 * <p>The pages ({@link Page}) fit in a terminal of 80 x 24. What is saved goes through {@link ModifyData}: the same checks, the same
 * summary, the same way of saving as the whole form.
 */
final class GuidedSetup {

    /** Where a step leads. */
    enum Go { NEXT, BACK, CANCEL }

    /** What can be typed for a name; more than a name has, to say what is wrong with it. */
    private static final Pattern NAME = Pattern.compile("[a-zA-Z0-9.:\\[\\]/-]*");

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
                new Welcome(I18n.tr("console.savedTitle"), org.daemoxcp.web.system.ServiceStart.on()
                        ? I18n.tr("console.guide.saved", Map.of("service", Product.ID)) : I18n.tr("console.guide.savedOff")).show(gui);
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
            int answer = MenuPages.pick(gui, I18n.tr("console.guide.name.title"), r.text() + "\n\n" + r.fix(),
                    I18n.tr("console.guide.again"), I18n.tr("console.guide.back"), I18n.tr("console.guide.goOn"));
            if (answer == 2) return Go.NEXT;
            if (answer != 0) return null;
        }
    }

    /** The DNS asked with a page that says so: without an answer it can take some seconds. */
    private OutsideCheck.Result waiting(String text, int port) {
        return MenuPages.wait(gui, I18n.tr("console.guide.name.title"), I18n.tr(text), say -> lookUp.apply(name, port));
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
        GivenKey given = new GivenKey();
        while (true) {
            Asked a = ask("console.guide.key.title", I18n.tr("console.guide.key.text"), true, false, given.shown(key));
            if (a.go() != Go.NEXT) return a.go();
            key = given.meant(a.values().get(0)).strip();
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

    // ===================== The page =====================

    /** The answer to a question: where to go, and what was typed. */
    private record Asked(Go go, List<String> values) {}

    /**
     * A page with its text, one field (of several lines for a PEM) or two with their names, and Next, Back, Cancel. Enter in
     * a field of one line goes to the next one, then to Next's button; Esc cancels.
     */
    private Asked ask(String title, String text, boolean pem, boolean who, String... values) {
        Page p = new Page(I18n.tr(title)).on(gui).gap().text(text).gap();
        for (int i = 0; i < values.length; i++)
            p.field(!who ? "" : I18n.tr(i == 0 ? "console.guide.who.name" : "console.guide.who.email"), values[i], pem, who || pem ? null : NAME);
        List<Go> leads = new ArrayList<>(List.of(Go.NEXT));
        p.buttons(I18n.tr("console.guide.next"));
        if (!title.equals("console.guide.name.title")) { p.buttons(I18n.tr("console.guide.back")); leads.add(Go.BACK); }
        if (pem) { p.clears(I18n.tr("console.clear")); leads.add(null); }
        p.buttons(I18n.tr("console.cancel"));
        leads.add(Go.CANCEL);
        int c = p.show(gui);
        return new Asked(c < Page.BUTTON ? Go.CANCEL : leads.get(c - Page.BUTTON), IntStream.range(0, values.length).mapToObj(p::typed).toList());
    }

    private void say(String title, String text) {
        new Welcome(I18n.tr(title), text).show(gui);
    }
}
