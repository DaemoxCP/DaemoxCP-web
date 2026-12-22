package org.daemoxcp.web;

import org.daemoxcp.web.i18n.I18n;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * The console's menu pauses once at the end of an option, after the last thing it says (VHOST-OVERHAUL.md stage 7, the
 * clean install of 12/12/2026). Option 3 ran nginx's script, whose own "Press ENTER" came first under "Nginx
 * installation, then PHP in its jail: completed", before PHP's jail was even started; then the jail was made and the
 * menu came back at once, so "PHP is ready in its jail" (or why not) was gone before anyone could read it. MySQL's
 * option (its socket into the jails) and Kafka's (its access) did the same.
 *
 * <p>Here: a script run by {@code executeScript} pauses at its end (it reads the ENTER waiting on standard input), one
 * run by {@code executeScriptFirst} or {@code executeScriptWithSecretsFirst} does not, with a failing script too; read
 * in the sources, the three options use the second and pause after their last line, before the menu comes back; the
 * job's name says what the script does (nginx only).
 *
 * <p>Usage, from the project's folder (it reads src/): {@code java -cp "tests:target/daemoxcp-web.jar"
 * org.daemoxcp.web.ConsolePauseTest}
 */
public class ConsolePauseTest {
    static int failed = 0;
    static final PrintStream OUT = System.out;

    static void check(String what, boolean ok) {
        OUT.println((ok ? "  OK   " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    public static void main(String[] args) throws Exception {
        // The tests' texts are English (tests in English), whatever the machine's language.
        I18n.setProcessLanguage("en");
        Path dir = Files.createTempDirectory("console-pause");
        Path good = dir.resolve("good.sh"), bad = dir.resolve("bad.sh");
        Files.writeString(good, "#!/bin/sh\necho installed\nexit 0\n");
        Files.writeString(bad, "#!/bin/sh\necho broken\nexit 3\n");
        String press = I18n.tr("console.pressEnter").trim();

        OUT.println("\n== A script's pause ==");
        boolean wasNonInteractive = Main.nonInteractive;
        Main.nonInteractive = false;
        try {
            Run r = run(() -> Main.executeScript(good.toString(), "test"));
            check("executeScript: done, and it pauses at its end (\"" + press + "\", the ENTER read)", r.ok && r.printed.contains(press) && r.left == 0);
            r = run(() -> Main.executeScriptFirst(good.toString(), "test"));
            check("executeScriptFirst: done, no pause (nothing read, no \"" + press + "\")", r.ok && !r.printed.contains(press) && r.left == 2);
            r = run(() -> Main.executeScriptFirst(bad.toString(), "test"));
            check("  a script that fails: said, no pause either (the option pauses at its end)", !r.ok && r.printed.contains("broken")
                    && r.printed.contains(I18n.tr("console.run.exitCode", Map.of("code", "3")).trim()) && !r.printed.contains(press) && r.left == 2);
            r = run(() -> Main.executeScriptFirst(dir.resolve("none.sh").toString(), "test"));
            check("  a script that is not there: said, no pause", !r.ok && !r.printed.contains(press) && r.left == 2);
            r = run(() -> Main.executeScriptWithSecretsFirst(good.toString(), "test", Map.of("DAEMOXCP_TEST_SECRET", "x")));
            check("executeScriptWithSecretsFirst: done, no pause", r.ok && !r.printed.contains(press) && r.left == 2);
            r = run(() -> Main.executeScriptWithSecrets(good.toString(), "test", Map.of("DAEMOXCP_TEST_SECRET", "x")));
            check("executeScriptWithSecrets: pauses at its end, as before", r.ok && r.printed.contains(press) && r.left == 0);
            r = run(() -> { Main.waitForEnter(); return true; });
            check("waitForEnter: \"" + press + "\", the ENTER read", r.printed.contains(press) && r.left == 0);
        } finally {
            Main.nonInteractive = wasNonInteractive;
        }

        OUT.println("\n== The menu's options with more after the script ==");
        Path main = Path.of("src/main/java/org/daemoxcp/web/Main.java");
        if (!Files.exists(main)) {
            check("the sources are next to the test (src/, as tests/README.md says)", false);
        } else {
            String code = Files.readString(main);
            for (String[] o : new String[][] {
                    {"executeScriptFirst(\"./install_scripts/install_nginx_php.sh\", I18n.tr(\"console.job.nginx\"))", "nginx, then PHP's jail and fail2ban"},
                    {"executeScriptWithSecretsFirst(\"./install_scripts/install_mysql.sh\", I18n.tr(\"console.job.mysql\")", "MySQL, then its socket into the jails"},
                    {"executeScriptFirst(\"./install_scripts/install_kafka.sh\", I18n.tr(\"console.job.kafka\"))", "Kafka, then its access"}}) {
                int at = code.indexOf(o[0]);
                int back = at < 0 ? -1 : code.indexOf("screen.startScreen();", at);
                String option = at < 0 || back < 0 ? "" : code.substring(at, back);
                int pause = option.lastIndexOf("waitForEnter();");
                int lastSaid = Math.max(option.lastIndexOf("System.out.println("), option.lastIndexOf("System.out.print("));
                check(o[1] + ": the script without its pause, one pause after the last line said, before the menu comes back",
                        at >= 0 && pause > 0 && pause > lastSaid && option.indexOf("waitForEnter();") == pause);
            }
            check("no other script run without a pause in the menu (each of the three above once)",
                    count(code, "executeScriptFirst(") == 2 + 1 && count(code, "executeScriptWithSecretsFirst(") == 1 + 1);
        }
        check("the nginx job's name says what its script does, nginx only (\"" + I18n.tr("console.job.nginx") + "\")",
                !I18n.tr("console.job.nginx").toLowerCase().contains("php"));

        OUT.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    /** Occurrences of a text: the declaration of a method counts as one. */
    static int count(String in, String what) {
        int n = 0;
        for (int i = in.indexOf(what); i >= 0; i = in.indexOf(what, i + 1)) n++;
        return n;
    }

    record Run(boolean ok, String printed, int left) {}

    interface Step { boolean go() throws Exception; }

    /** The step run with two ENTERs waiting on standard input: what it printed, and how many are left unread. */
    static Run run(Step step) throws Exception {
        InputStream realIn = System.in;
        PrintStream realOut = System.out;
        ByteArrayInputStream in = new ByteArrayInputStream("\n\n".getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        System.setIn(in);
        System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
        boolean ok;
        try {
            ok = step.go();
        } finally {
            System.setIn(realIn);
            System.setOut(realOut);
        }
        return new Run(ok, captured.toString(StandardCharsets.UTF_8), in.available());
    }
}
