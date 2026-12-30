package org.daemoxcp.web.system;

import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * fail2ban behind Cloudflare (26/11/2026): the panel refuses the addresses fail2ban bans, because pf only sees
 * Cloudflare's. Without fail2ban: the list is a temporary file, the requests are FakeExchange.
 *
 * <ol>
 *   <li>The action that keeps the list, and the jail with both actions.</li>
 *   <li>A jail written before gets the panel's action, and nothing else changes.</li>
 *   <li>The list: literal addresses only, IPv4 itself, IPv6 its /64, read again when the file changes.</li>
 *   <li>A banned address gets a 403 that says why, in JSON for the API; any other goes on.</li>
 * </ol>
 *
 *   (D=$(mktemp -d) && mkdir $D/database && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.system.Fail2banCloudflareTest)
 */
public class Fail2banCloudflareTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    public static void main(String[] args) throws Exception {
        action();
        migration();
        list();
        refusal();
        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static void action() {
        System.out.println("== 1. The action and the jail ==");
        String a = Fail2ban.actionText(), f = BannedAddresses.FILE;
        check("a ban adds the address once, an unban removes exactly that line, the file root only",
                a.contains("actionban = grep -qxF '<ip>' " + f + " || echo '<ip>' >> " + f)
                        && a.contains("actionunban = grep -vxF '<ip>' " + f + " > " + f + ".tmp; mv " + f + ".tmp " + f + "; chmod 600 " + f)
                        && a.contains("actionstart = touch " + f + " && chmod 600 " + f));
        check("  when fail2ban stops, its blocks end here too (the list emptied)", a.contains("actionstop = : > " + f) && a.contains("actionflush = : > " + f));
        LoginGuard.sshPorts = () -> new java.util.TreeSet<>(List.of(22));
        String jail = Fail2ban.jailText();
        check("the jail: pf's action with SSH's port left out, and the panel's on the next line",
                jail.contains("action   = pf[name=" + Fail2ban.JAIL + ", port=\"1:21,23:65535\"]\n           " + Fail2ban.PANEL_ACTION + "\n"));
        check("  and the jail already counts as having it", Fail2ban.withPanelAction(jail).equals(jail));
    }

    static final String OLD_JAIL = "[" + Fail2ban.JAIL + "]\nenabled  = true\nfilter   = " + Fail2ban.JAIL + "\nmaxretry = 5\n"
            + "action   = pf[name=" + Fail2ban.JAIL + ", actiontype=<allports>]\n";

    static void migration() {
        System.out.println("\n== 2. A jail written before ==");
        String sshd = "[sshd]\nenabled = true\naction = pf[name=sshd]\n\n";
        String before = sshd + OLD_JAIL + "\n[recidive]\nenabled = true\naction = pf[name=recidive]\n";
        String after = Fail2ban.withPanelAction(before);
        check("pf's action keeps its line, the panel's comes right after it",
                after.contains("action   = pf[name=" + Fail2ban.JAIL + ", actiontype=<allports>]\n           " + Fail2ban.PANEL_ACTION + "\n"));
        check("  the other jails are not touched", after.startsWith(sshd) && after.endsWith("\n[recidive]\nenabled = true\naction = pf[name=recidive]\n")
                && after.split(Fail2ban.PANEL_ACTION, -1).length - 1 == 1);
        check("  a second time: nothing more", Fail2ban.withPanelAction(after).equals(after));
        String ports = OLD_JAIL.replace("actiontype=<allports>]", "port=\"2096\"]");
        check("an action the administrator changed (the panel's port only): the panel's added after it",
                Fail2ban.withPanelAction(ports).contains("port=\"2096\"]\n           " + Fail2ban.PANEL_ACTION));
        String two = OLD_JAIL + "           sendmail[dest=root]\nbantime = 600\n";
        check("an action of several lines: the panel's after the last one, before the next setting",
                Fail2ban.withPanelAction(two).contains("sendmail[dest=root]\n           " + Fail2ban.PANEL_ACTION + "\nbantime = 600"));
        String none = "[" + Fail2ban.JAIL + "]\nenabled = true\n";
        check("a jail with no action of its own (fail2ban's default): left as it is", Fail2ban.withPanelAction(none).equals(none));
        check("no jail of the panel: left as it is", Fail2ban.withPanelAction(sshd).equals(sshd));
    }

    static void list() throws Exception {
        System.out.println("\n== 3. The list of banned addresses ==");
        List<BannedAddresses.Entry> l = BannedAddresses.parse("198.51.100.66\n2001:db8:1:2::66\nnot-an-address\n; rm -rf /\n\n");
        check("literal addresses only: the two of them", l.size() == 2);
        check("IPv4: the address itself, not its neighbour", null != BannedAddresses.covering(l, InetAddress.ofLiteral("198.51.100.66"))
                && null == BannedAddresses.covering(l, InetAddress.ofLiteral("198.51.100.67")));
        check("  the same address mapped into IPv6 (a dual-stack socket)", null != BannedAddresses.covering(l, InetAddress.ofLiteral("::ffff:198.51.100.66")));
        check("IPv6: its whole /64, not the next one", null != BannedAddresses.covering(l, InetAddress.ofLiteral("2001:db8:1:2:ffff::1"))
                && null == BannedAddresses.covering(l, InetAddress.ofLiteral("2001:db8:1:3::66")));
        Path tmp = Files.createTempFile("banned", ".list");
        Path saved = BannedAddresses.file;
        try {
            BannedAddresses.file = tmp;
            Files.writeString(tmp, "198.51.100.66\n");
            BannedAddresses.forget();
            check("from the file: banned", BannedAddresses.isBanned("198.51.100.66") && !BannedAddresses.isBanned("203.0.113.9"));
            Files.writeString(tmp, "203.0.113.9\n");
            BannedAddresses.forget();
            check("  the file changed (an unban, a ban): read again", !BannedAddresses.isBanned("198.51.100.66") && BannedAddresses.isBanned("203.0.113.9"));
            Files.delete(tmp);
            BannedAddresses.forget();
            check("  no file (fail2ban not installed): nobody", !BannedAddresses.isBanned("203.0.113.9"));
            check("a name is never looked up", !BannedAddresses.isBanned("example.com"));
        } finally {
            BannedAddresses.file = saved;
            BannedAddresses.forget();
            Files.deleteIfExists(tmp);
        }
    }

    static void refusal() throws Exception {
        System.out.println("\n== 4. The panel refuses a banned address ==");
        Path tmp = Files.createTempFile("banned", ".list");
        Path saved = BannedAddresses.file;
        try {
            BannedAddresses.file = tmp;
            Files.writeString(tmp, FakeExchange.IP + "\n");
            BannedAddresses.forget();
            int[] calls = {0};
            var handler = org.daemoxcp.web.webserver.SSLWebServer.refuseBanned(ex -> {
                calls[0]++;
                ex.sendResponseHeaders(200, -1);
                ex.close();
            });
            FakeExchange page = FakeExchange.run(handler, new FakeExchange("GET", "/", null));
            check("the sign-in page to a banned address: 403, the page's handler never called", page.status == 403 && calls[0] == 0);
            check("  it says why and how an administrator frees it", page.text().contains(FakeExchange.IP)
                    && page.text().contains("fail2ban-client unban ") && page.text().startsWith("<!doctype html>"));
            FakeExchange api = FakeExchange.run(handler, new FakeExchange("POST", "/api/login/console/verify", "{}"));
            check("  a sign-in attempt: 403 in JSON", api.status == 403 && api.json().optBoolean("success", true) == false
                    && api.json().getString("error").contains("fail2ban-client unban "));
            FakeExchange other = new FakeExchange("GET", "/", null);
            other.ip = "198.51.100.200";
            FakeExchange.run(handler, other);
            check("another address: the panel as always", other.status == 200 && calls[0] == 1);
        } finally {
            BannedAddresses.file = saved;
            BannedAddresses.forget();
            Files.deleteIfExists(tmp);
        }
    }
}
