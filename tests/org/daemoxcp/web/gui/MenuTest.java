package org.daemoxcp.web.gui;

import com.googlecode.lanterna.TerminalSize;
import com.googlecode.lanterna.gui2.DefaultWindowManager;
import com.googlecode.lanterna.gui2.EmptySpace;
import com.googlecode.lanterna.gui2.MultiWindowTextGUI;
import com.googlecode.lanterna.input.KeyStroke;
import com.googlecode.lanterna.input.KeyType;
import com.googlecode.lanterna.screen.TerminalScreen;
import com.googlecode.lanterna.terminal.virtual.DefaultVirtualTerminal;
import org.daemoxcp.web.i18n.I18n;

import java.util.List;

/**
 * The terminal menu in the smallest terminal the README asks for, 80 columns by 24 rows, in both languages: the line that
 * says the next step whole at the top, the nine entries whole and in the order the guides number them, the button to go
 * out; also with the warning that the work part did not start, however long its reason is. Option 9 closes the menu with
 * its number, without a question, because it only reads.
 *
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.gui.MenuTest
 */
public class MenuTest {

    static final int COLUMNS = 80, ROWS = 24;
    static final List<String> ENTRIES = List.of("timezone", "panelData", "nginx", "mysql", "kafka", "rootPassword", "accessCode", "start", "check");
    static int failed = 0;
    static DefaultVirtualTerminal terminal;
    static volatile Throwable broken;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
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
    static String words(String s) {
        return s.replaceAll("[\\u2500-\\u257F]", " ").replaceAll("\\s+", " ").trim();
    }

    /** The menu opened with these two lines, read, and closed with the key; the screen it drew, and the option chosen. */
    record Drawn(String screen, int option) {}

    static Drawn draw(String lang, String next, String workPart, char choice) throws Exception {
        terminal = new DefaultVirtualTerminal(new TerminalSize(COLUMNS, ROWS));
        TerminalScreen screen = new TerminalScreen(terminal);
        screen.startScreen();
        Chooser.nextStep = () -> next;
        Chooser.workPartReason = () -> workPart;
        Chooser[] menu = new Chooser[1];
        Thread t = new Thread(() -> {
            try {
                I18n.setCurrent(lang);
                menu[0] = new Chooser();
                menu[0].run(new MultiWindowTextGUI(screen, new DefaultWindowManager(), new EmptySpace()));
            } catch (Throwable e) {
                broken = e;
            }
        }, "menu");
        t.setDaemon(true);
        t.start();
        String last = words(I18n.t(lang, "console.exit", java.util.Map.of())), s = "";
        for (int i = 0; i < 200 && broken == null; i++) {
            s = screen();
            if (words(s).contains(last)) { Thread.sleep(80); s = screen(); break; }
            Thread.sleep(50);
        }
        // The last entry: End, then Enter; or the button, one Tab after the list.
        if (choice == '9') terminal.addInput(new KeyStroke(KeyType.End));
        else terminal.addInput(new KeyStroke(KeyType.Tab));
        terminal.addInput(new KeyStroke(KeyType.Enter));
        t.join(10_000);
        if (t.isAlive()) { System.out.println(screen()); broken = new IllegalStateException("the menu did not close"); }
        return new Drawn(s, menu[0] == null ? -1 : menu[0].option);
    }

    static void whole(String lang, String what, String next, String workPart) throws Exception {
        Drawn d = draw(lang, next, workPart, '9');
        String w = words(d.screen());
        boolean ok = true;
        int at = 0;
        for (String e : ENTRIES) {
            String text = words(I18n.t(lang, "console.menu." + e, java.util.Map.of()));
            int found = w.indexOf(text, at);
            if (found < 0) { ok = false; System.out.println("         not whole, or out of order: " + text); } else at = found + text.length();
        }
        check(lang + ", " + what + ": the nine entries, whole and in order", ok);
        check(lang + ", " + what + ": the button to go out", w.contains(words(I18n.t(lang, "console.exit", java.util.Map.of()))));
        if (workPart != null) check(lang + ", " + what + ": the warning takes the next step's place", !w.contains(words(next)));
        else if (!next.isEmpty()) check(lang + ", " + what + ": the next step, whole and before the entries", w.contains(words(next))
                && w.indexOf(words(next)) < w.indexOf(words(I18n.t(lang, "console.menu.timezone", java.util.Map.of()))));
        if (workPart != null && workPart.length() < 200) check(lang + ", " + what + ": the reason, whole", w.contains(workPart));
        if (workPart != null && workPart.length() >= 200) check(lang + ", " + what + ": the reason cut, and that it is", w.contains(workPart.substring(0, 120)) && w.contains(" ..."));
        check(lang + ", " + what + ": option 9 closes it with its number, without a question", d.option() == 9);
        if (failed > 0) System.out.println(d.screen());
    }

    public static void main(String[] args) throws Exception {
        for (String lang : new String[]{"en", "it"}) {
            System.out.println("== " + lang + " ==");
            whole(lang, "everything done", "", null);
            for (String k : new String[]{"name", "nginx", "php", "patches", "mysql", "start", "boot"})
                whole(lang, "next step " + k, I18n.t(lang, "console.next." + k, java.util.Map.of()), null);
            whole(lang, "the work part down", I18n.t(lang, "console.next.start", java.util.Map.of()),
                    "the work part did not answer on /var/run/daemoxcp-web-work/work.sock within 60 seconds: see /var/log/daemoxcp-web-work.log");
            whole(lang, "the work part down, a very long reason", I18n.t(lang, "console.next.start", java.util.Map.of()), "a reason that never ends ".repeat(40).trim());
            check(lang + ": the button closes it with 0", draw(lang, "", null, '0').option() == 0);
        }
        if (broken != null) { broken.printStackTrace(System.out); failed++; }
        System.out.println(failed == 0 ? "ALL OK" : failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
