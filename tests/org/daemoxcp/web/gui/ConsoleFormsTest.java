package org.daemoxcp.web.gui;

import org.daemoxcp.web.i18n.I18n;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Rule r4 in the server's console (PAGES-SHAPE.md section 18): the configuration's form (ModifyData), the MySQL root
 * password (ConsoleCommands) and the time zone (Main) check a value as it was typed. A value with a space at its start
 * or its end is refused with its field's name, never trimmed: until 06/12/2026 every field of the form was trimmed
 * before it was checked (a MySQL root password ending with a space was saved without it), the console's MySQL root
 * password took any text, and the time zone was trimmed. Certificate, key and chain: a path follows the same rule; a
 * pasted PEM keeps the line ends around it, which are the PEM's own text.
 *
 * From a folder that links src/:
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.gui.ConsoleFormsTest
 */
public class ConsoleFormsTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static final String PORT = "2096", HOST = "panel.example.com", PREFIX = "dxcp", USER = "admin", EMAIL = "admin@example.com",
            PASSWORD = "Secret-123";
    static final String PEM = "-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----";

    static ModifyData.Typed good() {
        return new ModifyData.Typed(PORT, HOST, PREFIX, USER, EMAIL, PASSWORD, "", "", "");
    }

    static String edge(String field) {
        return I18n.tr("console.cfg.edgeSpaces", Map.of("field", I18n.tr(field)));
    }

    /** The one problem a form with this field changed has, or a text saying there were several or none. */
    static String only(ModifyData.Typed t) {
        List<String> p = ModifyData.problems(t);
        return p.size() == 1 ? p.get(0) : p.size() + " problems: " + p;
    }

    public static void main(String[] args) throws Exception {
        I18n.setCurrent("en");
        System.out.println("== The configuration's form, as typed ==");
        check("a form as it should be: nothing to say (" + ModifyData.problems(good()) + ")", ModifyData.problems(good()).isEmpty());
        ModifyData.Typed g = good();
        String[][] edges = {
                {"port", "console.cfg.field.port"}, {"host", "console.cfg.field.host"}, {"prefix", "console.cfg.field.prefix"},
                {"username", "console.cfg.field.username"}, {"email", "console.cfg.field.email"}, {"mysql", "console.cfg.field.mysql"}};
        for (String[] e : edges) {
            for (String how : List.of("end", "start")) {
                ModifyData.Typed t = switch (e[0]) {
                    case "port" -> new ModifyData.Typed(spaced(PORT, how), g.host(), g.prefix(), g.username(), g.email(), g.mysqlPassword(), "", "", "");
                    case "host" -> new ModifyData.Typed(g.port(), spaced(HOST, how), g.prefix(), g.username(), g.email(), g.mysqlPassword(), "", "", "");
                    case "prefix" -> new ModifyData.Typed(g.port(), g.host(), spaced(PREFIX, how), g.username(), g.email(), g.mysqlPassword(), "", "", "");
                    case "username" -> new ModifyData.Typed(g.port(), g.host(), g.prefix(), spaced(USER, how), g.email(), g.mysqlPassword(), "", "", "");
                    case "email" -> new ModifyData.Typed(g.port(), g.host(), g.prefix(), g.username(), spaced(EMAIL, how), g.mysqlPassword(), "", "", "");
                    default -> new ModifyData.Typed(g.port(), g.host(), g.prefix(), g.username(), g.email(), spaced(PASSWORD, how), "", "", "");
                };
                String said = only(t);
                check("  the " + e[0] + " with a space at its " + how + ": refused with its field's name, never trimmed (" + said + ")",
                        said.equals(edge(e[1])) && said.contains(I18n.tr(e[1])));
            }
        }
        check("  the line names the field in Italian too", I18n.t("it", "console.cfg.edgeSpaces", Map.of("field", I18n.t("it", "console.cfg.field.mysql")))
                .startsWith("Password di root di MySQL: "));
        check("the MySQL root password left empty: kept, nothing to say",
                ModifyData.problems(new ModifyData.Typed(PORT, HOST, PREFIX, USER, EMAIL, "", "", "", "")).isEmpty());
        check("  a password outside its characters: refused with them, not as a space",
                only(new ModifyData.Typed(PORT, HOST, PREFIX, USER, EMAIL, "pässword", "", "", ""))
                        .equals(I18n.tr("console.cfg.mysqlBad", Map.of("hint", "[a-z A-Z 0-9 ! @ # $ % ^ & * ( ) _ + - = [ ] { } | ; : , . ?] (4-128)"))));
        check("the email left empty: nothing to say", ModifyData.problems(new ModifyData.Typed(PORT, HOST, PREFIX, USER, "", PASSWORD, "", "", "")).isEmpty());

        System.out.println("\n== Certificate, key and chain ==");
        check("a pasted PEM with its line ends around it: nothing to say (the PEM's own text)",
                ModifyData.problems(new ModifyData.Typed(PORT, HOST, PREFIX, USER, EMAIL, PASSWORD, "\n" + PEM + "\n", PEM + "\n", PEM + "\n\n")).isEmpty());
        check("a path with a space at its end: refused with the field's name",
                only(new ModifyData.Typed(PORT, HOST, PREFIX, USER, EMAIL, PASSWORD, "/root/panel.crt ", "/root/panel.key", ""))
                        .equals(edge("console.cfg.certName")));
        check("  the key's path at its start, the chain's: the same",
                only(new ModifyData.Typed(PORT, HOST, PREFIX, USER, EMAIL, PASSWORD, "/root/panel.crt", " /root/panel.key", "")).equals(edge("console.cfg.keyName"))
                        && only(new ModifyData.Typed(PORT, HOST, PREFIX, USER, EMAIL, PASSWORD, "", "", "/root/chain.pem\t")).equals(edge("console.cfg.chainName")));
        check("a certificate without its key: said",
                only(new ModifyData.Typed(PORT, HOST, PREFIX, USER, EMAIL, PASSWORD, PEM, "", "")).equals(I18n.tr("console.cfg.keyNeeded")));

        System.out.println("\n== The console's MySQL root password ==");
        check("a password of its characters: taken", ModifyData.mysqlPasswordProblem(PASSWORD) == null);
        check("  with a space at its end or start: refused, never trimmed",
                edge("console.cfg.field.mysql").equals(ModifyData.mysqlPasswordProblem(PASSWORD + " "))
                        && edge("console.cfg.field.mysql").equals(ModifyData.mysqlPasswordProblem(" " + PASSWORD)));
        check("  any text no longer taken: too short, a letter outside ASCII, a space inside",
                ModifyData.mysqlPasswordProblem("abc") != null && ModifyData.mysqlPasswordProblem("pässword") != null
                        && ModifyData.mysqlPasswordProblem("two words") != null);

        System.out.println("\n== The time zone ==");
        check("a zone with a space at its edge: refused (" + org.daemoxcp.web.system.SystemTimeZone.problem(" Europe/Rome") + ")",
                org.daemoxcp.web.system.SystemTimeZone.problem(" Europe/Rome") != null
                        && org.daemoxcp.web.system.SystemTimeZone.problem("Europe/Rome ") != null);
        if (Files.isDirectory(Path.of("/usr/share/zoneinfo")))
            check("  the same as typed without it: taken", org.daemoxcp.web.system.SystemTimeZone.problem("Europe/Rome") == null);

        System.out.println("\n== The sources ==");
        Path src = Path.of("src/main/java/org/daemoxcp/web");
        if (Files.isDirectory(src)) {
            String form = Files.readString(src.resolve("gui/ModifyData.java"));
            check("the form trims nothing it checks or saves", !form.contains(".trim()") && !form.contains("getText().strip()"));
            String console = Files.readString(src.resolve("ConsoleCommands.java"));
            int asked = console.indexOf("console.rootPw.ask"), checked = console.indexOf("ModifyData.mysqlPasswordProblem(newPassword)"),
                    altered = console.indexOf("ALTER USER 'root'@'localhost'");
            check("the console's MySQL root password checked before MySQL is asked", asked > 0 && checked > asked && altered > checked);
            String main = Files.readString(src.resolve("Main.java"));
            int zoneAt = main.indexOf("console.tz.ask"), zoneEnd = main.indexOf("executeScript(", Math.max(zoneAt, 0));
            String list = Files.readString(src.resolve("gui/ZoneList.java"));
            check("the time zone checked as typed", zoneAt > 0 && zoneEnd > zoneAt && !main.substring(zoneAt, zoneEnd).matches("(?s).*(trim|strip)\\(\\).*")
                    && list.contains("SystemTimeZone::problem") && !list.matches("(?s).*(trim|strip)\\(\\).*"));
        } else {
            check("the sources are here (run from the folder with src/)", false);
        }
        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static String spaced(String v, String how) {
        return how.equals("end") ? v + " " : " " + v;
    }
}
