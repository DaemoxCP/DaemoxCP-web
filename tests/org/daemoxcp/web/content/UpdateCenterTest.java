package org.daemoxcp.web.content;

import org.daemoxcp.web.i18n.I18n;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The "Update the server" card of the Updates page (UPDATES-LIKE-MAIL.md, stage 5; assets/update-center.js, the mail
 * panel's model):
 *
 * <ol>
 *   <li>the page: the card first, its rows in order (everything, FreeBSD, packages, jails, MySQL, restart), then the
 *       panel's version, then the branch; the places the other scripts draw in kept; the card's script after the
 *       scripts it uses;</li>
 *   <li>no update button of its own on a package's row or a jail's row: the updates are steps of "Update
 *       everything";</li>
 *   <li>the script asks only for actions that exist, the reads with the view permission, the changes only with the
 *       manage one, each change with the word the server wants;</li>
 *   <li>the steps it sends are the kinds the server runs, a jail's with its "phpVersion" (the closed list refuses
 *       "version" carrying "8.4");</li>
 *   <li>the card hears the package list, the jails and the restart from the scripts that read them, and its buttons
 *       are actions it registers;</li>
 *   <li>every text it uses exists in English and Italian with the same placeholders, the counted ones in both plural
 *       forms.</li>
 * </ol>
 *
 *   (D=$(mktemp -d) && cd $D && ln -s "$OLDPWD/src" src && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.content.UpdateCenterTest)
 */
public class UpdateCenterTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static String read(String path) throws Exception {
        return Files.readString(Path.of(path));
    }

    static Set<String> found(String text, String regex) {
        Set<String> out = new TreeSet<>();
        Matcher m = Pattern.compile(regex).matcher(text);
        while (m.find()) out.add(m.group(1));
        return out;
    }

    static boolean inOrder(String text, String... parts) {
        int at = -1;
        for (String p : parts) {
            int i = text.indexOf(p);
            if (i <= at) return false;
            at = i;
        }
        return true;
    }

    @SuppressWarnings("unchecked")
    static <T> T field(String cls, String name) throws Exception {
        Field f = Class.forName(cls).getDeclaredField(name);
        f.setAccessible(true);
        return (T) f.get(null);
    }

    public static void main(String[] args) throws Exception {
        String html = read("src/main/resources/pages/updates.html");
        String js = read("src/main/resources/assets/update-center.js");
        String system = read("src/main/resources/assets/system.js");
        String updates = read("src/main/resources/assets/pages/updates.js");
        String reboot = read("src/main/resources/assets/panel-reboot.js");

        System.out.println("== 1. The page: the card first, its rows in order, then the panel's version and the branch");
        check("the card, then the panel's version, then the branch", inOrder(html, "id=\"update-center\"", "id=\"panelRelease\"", "id=\"branch\""));
        check("its rows in order: everything, FreeBSD, packages, jails, MySQL, restart", inOrder(html, "id=\"uc-all\"", "id=\"uc-os\"",
                "id=\"uc-packages\"", "id=\"uc-jails\"", "id=\"uc-mysql\"", "id=\"uc-reboot\""));
        for (String id : List.of("os-target", "os-result", "os-log", "pk-body", "pkg-result", "jailUpdList", "jailUpdResult", "jailUpdLog",
                "my84-result", "my84-log", "my84-backups", "upd-result", "branch-body", "relOutcome", "relUpdate"))
            check("the place " + id + " kept, once", html.split("id=\"" + id + "\"", -1).length == 2);
        check("the card's script loaded after system-api.js and system.js", html.contains("{{SCRIPTS:updates:system-api.js,system.js,update-center.js}}"));
        check("it is an asset the panel serves", Assets.exists("update-center.js"));
        check("the state line and the job in progress said to screen readers", html.contains("id=\"ucState\" role=\"status\"")
                && html.contains("id=\"ucRunning\" role=\"status\" aria-live=\"polite\""));

        System.out.println("== 2. No update button of its own on a package's row or a jail's row");
        check("no package row opens its own update (pkUpdOpen)", !system.contains("data-action=\"pkUpdOpen\""));
        check("no jail row runs its own update (jailUpdUpdate, jail_update)", !updates.contains("jailUpdUpdate") && !updates.contains("'jail_update'"));
        check("a jail's release upgrade stays in its row, with its way back", updates.contains("data-action=\"jailUpdRelease\""));

        System.out.println("== 3. The actions it asks for");
        Set<String> asked = found(js, "sysApi\\)?\\(?'([a-z_0-9]+)'");
        asked.addAll(found(js, "read\\('([a-z_0-9]+)'"));
        Map<?, ?> actions = field("org.daemoxcp.web.handlers.system.SystemApi", "ACTIONS");
        Map<?, ?> perms = field("org.daemoxcp.web.webserver.Routes", "SYSTEM_ACTIONS");
        check("it asks for the card's actions: " + asked, asked.containsAll(Set.of("os_patch_status", "interruption_status", "interruption_dismiss",
                "package_turn", "update_job_status", "updates_search", "updates_status", "package_preflight", "update_everything")));
        Set<String> missing = new TreeSet<>(asked);
        missing.removeIf(actions::containsKey);
        check("each one an action of /system_api" + (missing.isEmpty() ? "" : ": not " + missing), missing.isEmpty());
        for (String view : List.of("os_patch_status", "interruption_status", "package_turn", "update_job_status", "updates_status", "package_preflight"))
            check(view + " readable with system.view", "system.view".equals(perms.get(view)));
        for (String change : List.of("updates_search", "update_everything", "interruption_dismiss"))
            check(change + " not with system.view alone", !"system.view".equals(perms.get(change)));
        String server = read("src/main/java/org/daemoxcp/web/handlers/system/UpdateEverything.java");
        check("update_everything sent with the word the server wants", js.contains("sysApi('update_everything', { confirm: 'UPDATE'")
                && server.contains("\"UPDATE\".equals(req.optString(\"confirm\""));
        check("updates_search sent with the word the server wants", js.contains("sysApi('updates_search', { confirm: 'SEARCH' })")
                && server.contains("\"SEARCH\".equals(call.req().optString(\"confirm\""));
        check("the confirmation lists the steps before anything starts", js.indexOf("await panelAsk(") > 0
                && js.indexOf("await panelAsk(") < js.indexOf("sysApi('update_everything'"));

        System.out.println("== 4. The steps it sends");
        Map<String, Integer> places = field("org.daemoxcp.web.handlers.system.UpdateEverything", "PLACE");
        Set<String> kinds = found(js, "\\{ kind: '([a-z]+)'");
        check("the kinds sent " + kinds + " are the server's " + new TreeSet<>(places.keySet()), !kinds.isEmpty() && kinds.equals(places.keySet()));
        check("a jail's step names its PHP version as phpVersion, never version", js.contains("{ kind: 'jail', phpVersion: g.phpVersion }")
                && !js.contains("kind: 'jail', version"));
        check("the changes shown go with the steps (approved)", js.contains("approved: Object.keys(approved).map(n => ({ name: n, to: approved[n] }))"));
        check("a step held by a package an earlier step updates goes without a fingerprint, checked at its turn",
                js.contains("signature: ''") && js.contains("allDeferred"));
        check("the packages' plan that removes or downgrades a package is not offered", js.contains("c.type === 'remove' || c.type === 'downgrade'"));

        System.out.println("== 5. What the card hears, and its buttons");
        check("the package list tells the card (upd:packages)", system.contains("new CustomEvent('upd:packages', { detail: r })")
                && js.contains("addEventListener('upd:packages'"));
        check("the jails' list tells the card, even with no jail (upd:jails)", updates.contains("new CustomEvent('upd:jails', { detail: told })")
                && updates.split("tell\\(\\)", -1).length >= 4 && js.contains("addEventListener('upd:jails'"));
        check("the restart strip tells the card (panel:reboot)", reboot.contains("new CustomEvent('panel:reboot', { detail: r })")
                && js.contains("addEventListener('panel:reboot'"));
        Set<String> buttons = found(js, "ucButton\\('[^']*', '[^']*', [^,]+, '([A-Za-z]+)'");
        buttons.addAll(found(html, "data-action=\"(uc[A-Za-z]+)\""));
        Set<String> registered = found(js.substring(js.lastIndexOf("panelActions({")), "\\n    ([A-Za-z]+): function");
        Set<String> notRegistered = new TreeSet<>(buttons);
        notRegistered.removeIf(b -> registered.contains(b) || system.contains("    " + b + ": function") || reboot.contains(b + ": " + b));
        check("its buttons " + buttons + " are registered actions" + (notRegistered.isEmpty() ? "" : ": not " + notRegistered),
                notRegistered.isEmpty() && buttons.size() >= 8);
        check("its buttons wait while a package job runs", js.contains("b.disabled = busy"));

        System.out.println("== 6. Its texts, in English and Italian");
        Set<String> keys = found(js, "[^n]t\\('([A-Za-z0-9_.]+)'");
        keys.addAll(found(html, "\\{\\{t:([A-Za-z0-9_.]+)\\}\\}"));
        keys.addAll(found(updates, "t\\('(uc\\.[A-Za-z0-9_.]+)'"));
        Set<String> plural = found(js, "tn\\('([A-Za-z0-9_.]+)'");
        for (String p : plural) { keys.add(p + ".one"); keys.add(p + ".other"); }
        boolean all = true;
        for (String k : keys) {
            String en = I18n.t("en", k), it = I18n.t("it", k);
            boolean ok = !en.equals(k) && !it.equals(k) && placeholders(en).equals(placeholders(it));
            if (!ok) System.out.println("    missing or different: " + k);
            all &= ok;
        }
        check(keys.size() + " keys in both languages, the same placeholders (" + plural.size() + " counted, both forms)", all && keys.size() > 80);
        boolean counted = true;
        for (String p : plural) {
            boolean ok = I18n.t("en", p + ".other").contains("{n}") || !I18n.t("en", p + ".one").contains("{n}");
            if (!ok) System.out.println("    counted without {n}: " + p);
            counted &= ok;
        }
        check("a counted text says its number in the plural form", counted);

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
