package org.daemoxcp.web.content;

import org.daemoxcp.web.i18n.I18n;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The restart strip at the top of every page (UPDATES-LIKE-MAIL.md, stage 5; assets/panel-reboot.js):
 *
 * <ol>
 *   <li>the frame has its place only for whoever sees the system, with the button and the window only for whoever can
 *       change it, the window in a template (its h2 must not come before the page's h1), once;</li>
 *   <li>every page loads panel-reboot.js once, after panel.js, whose helpers it uses;</li>
 *   <li>the script asks only for actions that exist: reboot_state readable with the view permission (the strip of a
 *       viewer, and reboot_preview, which changes nothing), the restart and its cancelling only with the manage one,
 *       and the restart with the word the server wants;</li>
 *   <li>a scheduled restart locks the page's content and says why; the lost session while the restart is awaited does
 *       not send the page away at once (panel.js), and the sign-in page says the server restarted;</li>
 *   <li>every text the script uses exists in English and Italian, with the same placeholders.</li>
 * </ol>
 *
 *   (D=$(mktemp -d) && cd $D && ln -s "$OLDPWD/src" src && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.content.RestartStripTest)
 */
public class RestartStripTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static int count(String text, String part) {
        int n = 0;
        for (int i = text.indexOf(part); i >= 0; i = text.indexOf(part, i + 1)) n++;
        return n;
    }

    static String page(Layout.Viewer viewer) {
        return Layout.expand("<body>\n" + Layout.placeholder("updates") + "\n<main id=\"main\"><h1>x</h1></main>\n</body>", "en",
                Set.of("nginx", "php", "mysql"), viewer);
    }

    public static void main(String[] args) throws Exception {
        System.out.println("== 1. The frame: the strip's place for whoever sees the system, the window for whoever changes it");
        String superadmin = page(new Layout.Viewer("a", "superadmin", org.daemoxcp.web.security.AuthStore.permissionsOf("superadmin")));
        String viewer = page(new Layout.Viewer("v", "viewer", org.daemoxcp.web.security.AuthStore.permissionsOf("viewer")));
        String none = page(new Layout.Viewer("n", "operator", Set.of("home.view")));
        check("superadmin: the strip's place once, hidden, with the button", count(superadmin, "id=\"panelRebootBanner\"") == 1
                && superadmin.contains("id=\"panelRebootBanner\" hidden data-can-reboot=\"true\""));
        check("superadmin: the window once, inside a template, its button an action", count(superadmin, "id=\"panelRebootModal\"") == 1
                && superadmin.indexOf("<template id=\"panelRebootTemplates\">") < superadmin.indexOf("id=\"panelRebootModal\"")
                && superadmin.indexOf("id=\"panelRebootModal\"") < superadmin.indexOf("</template>", superadmin.indexOf("panelRebootTemplates"))
                && superadmin.contains("id=\"panelRebootGo\" data-action=\"panelRebootGo\""));
        check("superadmin: the three times, 1, 5 and 15 minutes, labelled", superadmin.contains("for=\"panelRebootIn1\"")
                && superadmin.contains("for=\"panelRebootIn5\"") && superadmin.contains("for=\"panelRebootIn15\"")
                && superadmin.contains("value=\"1\" checked"));
        check("superadmin: the strip after the top bar, before the page's content",
                superadmin.indexOf("</header>") < superadmin.indexOf("panelRebootBanner")
                        && superadmin.indexOf("panelRebootBanner") < superadmin.indexOf("<main"));
        boolean viewerSees = org.daemoxcp.web.security.AuthStore.permissionsOf("viewer").contains("system.view");
        check("a viewer (system.view " + viewerSees + "): the strip without the button, no window",
                !viewerSees || (viewer.contains("data-can-reboot=\"false\"") && !viewer.contains("panelRebootModal")));
        check("without system.view: no strip, no window", !none.contains("panelRebootBanner") && !none.contains("panelRebootModal"));
        check("the sign-in page (no frame): no strip",
                !Layout.expand("<body>" + Layout.LANGUAGE_SWITCH + "</body>", "en", Set.of(), Layout.Viewer.NOBODY).contains("panelRebootBanner"));

        System.out.println("== 2. Every page loads panel-reboot.js once, after panel.js");
        String head = Pages.head("updates");
        int panel = head.indexOf("/assets/panel.js"), reboot = head.indexOf("/assets/panel-reboot.js");
        check("in the head, once, after panel.js", panel >= 0 && reboot > panel && count(head, "/assets/panel-reboot.js") == 1);
        check("it is an asset the panel serves", Assets.exists("panel-reboot.js"));

        System.out.println("== 3. The actions it asks for");
        String js = Files.readString(Path.of("src/main/resources/assets/panel-reboot.js"));
        Set<String> asked = new TreeSet<>();
        Matcher m = Pattern.compile("panelRebootApi\\('([a-z_]+)'").matcher(js);
        while (m.find()) asked.add(m.group(1));
        check("reboot_state, reboot_preview, reboot_now, reboot_cancel: " + asked,
                asked.equals(new TreeSet<>(Set.of("reboot_state", "reboot_preview", "reboot_now", "reboot_cancel"))));
        Class<?> api = Class.forName("org.daemoxcp.web.handlers.system.SystemApi");
        Field actionsField = api.getDeclaredField("ACTIONS");
        actionsField.setAccessible(true);
        Map<?, ?> actions = (Map<?, ?>) actionsField.get(null);
        check("each one an action of /system_api", asked.stream().allMatch(actions::containsKey));
        Class<?> routes = Class.forName("org.daemoxcp.web.webserver.Routes");
        Field systemActions = routes.getDeclaredField("SYSTEM_ACTIONS");
        systemActions.setAccessible(true);
        Map<?, ?> perms = (Map<?, ?>) systemActions.get(null);
        check("reboot_state readable with system.view (a viewer's strip): " + perms.get("reboot_state"), "system.view".equals(perms.get("reboot_state")));
        check("reboot_now and reboot_cancel not with system.view alone; reboot_preview, which changes nothing, with it: "
                        + perms.get("reboot_preview"), !"system.view".equals(perms.get("reboot_now"))
                        && !"system.view".equals(perms.get("reboot_cancel")) && "system.view".equals(perms.get("reboot_preview")));
        String server = Files.readString(Path.of("src/main/java/org/daemoxcp/web/handlers/system/SystemServer.java"));
        check("the restart sent with the word the server wants", js.contains("confirm: 'REBOOT THE SERVER'")
                && server.contains("\"REBOOT THE SERVER\".equals"));
        check("the minutes only from the window's three choices", js.contains("input[name=\"panelRebootMinutes\"]:checked"));
        check("its buttons are actions registered by the script", js.contains("panelActions({")
                && js.contains("panelRebootOpen: panelRebootOpen") && js.contains("panelRebootGo: panelRebootGo")
                && js.contains("panelRebootCancel: panelRebootCancel"));

        System.out.println("== 4. A scheduled restart: the page locked, the session lost while awaited, the sign-in");
        check("the lock follows the state read", js.contains("panelRestartLock(!!(r && r.success && r.scheduled))"));
        check("clicks in the page's content stopped, the strip and the windows left", js.contains("el.closest('#main')")
                && js.contains("#panelRebootBanner, .modal") && js.contains("e.stopImmediatePropagation()"));
        String css = Files.readString(Path.of("src/main/resources/assets/frame.css"));
        check("the locked buttons look switched off (frame.css)", css.contains("body.panel-restart-locked #main .btn"));
        String panelJs = Files.readString(Path.of("src/main/resources/assets/panel.js"));
        check("panel.js: a lost session does not send the page away while the restart is awaited",
                panelJs.contains("&& !window.panelRebootPending"));
        check("the page goes to the sign-in after the server was down, or long after the time (a page that slept), never at the first lost session",
                js.contains("if (panelReboot.sawDown || Date.now() > panelReboot.at + 3 * 60000)")
                && js.contains("location.replace('/index?session=' + (panelReboot.sawDown ? 'rebooted' : 'ended'))"));
        check("  counted by the server's own time, which the answer carries", js.contains("Date.now() + (r.at - r.now)")
                && Files.readString(Path.of("src/main/java/org/daemoxcp/web/handlers/system/UpdateEverything.java"))
                        .contains("r.put(\"at\", lock.at()).put(\"now\", System.currentTimeMillis())"));
        String signIn = Files.readString(Path.of("src/main/resources/assets/pages/sign-in.js"));
        check("the sign-in page says the server restarted", signIn.contains("rebooted: 'login.sessionRebooted'"));

        System.out.println("== 5. Its texts, in English and Italian");
        Set<String> keys = new TreeSet<>();
        m = Pattern.compile("panelTr\\('([A-Za-z0-9_.]+)'").matcher(js);
        while (m.find()) keys.add(m.group(1));
        keys.add("login.sessionRebooted");
        m = Pattern.compile("\\{\\{t:([A-Za-z0-9_.]+)\\}\\}").matcher(Layout.REBOOT_DIALOG);
        while (m.find()) keys.add(m.group(1));
        boolean all = true;
        for (String k : keys) {
            String en = I18n.t("en", k), it = I18n.t("it", k);
            boolean ok = !en.equals(k) && !it.equals(k) && placeholders(en).equals(placeholders(it));
            if (!ok) System.out.println("    missing or different: " + k);
            all &= ok;
        }
        check(keys.size() + " keys in both languages, the same placeholders", all && keys.size() > 15);

        System.out.println(failed == 0 ? "ALL OK" : failed + " FAILED");
        if (failed > 0) System.exit(1);
    }

    static Set<String> placeholders(String text) {
        Set<String> out = new TreeSet<>();
        Matcher m = Pattern.compile("\\{([a-z]+)\\}").matcher(text);
        while (m.find()) out.add(m.group(1));
        return out;
    }
}
