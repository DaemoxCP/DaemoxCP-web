package org.daemoxcp.web.handlers.system;

import org.daemoxcp.web.webserver.Access;
import org.daemoxcp.web.webserver.Routes;

import java.util.List;

/**
 * "Check the installation" and "Who can open this panel": who may ask for them, that they are asked one at a time out of
 * the handlers' lock, and when the guide proposes the rule for the panel's name only (a site in the panel's own domain).
 *
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.handlers.system.SystemInstallTest
 */
public class SystemInstallTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    public static void main(String[] args) {
        System.out.println("== Who, and how ==");
        Access sys = Routes.all().stream().filter(r -> "/system_api".equals(r.path())).findFirst().orElseThrow().access();
        check("the installation: whoever sees the server", "system.view".equals(sys.actionPermission("install_check")));
        for (String a : List.of("panel_door_status", "panel_door_check")) {
            check(a + ": the settings' permission", "settings.manage".equals(sys.actionPermission(a)));
            check(a + ": in the table of the actions", SystemApi.ACTIONS.containsKey(a));
        }
        for (String a : List.of("install_check", "panel_door_status", "panel_door_check"))
            check(a + ": only a reading, no confirmation asked", !sys.needsConfirmation("POST", a) && !sys.changes("POST", a));
        check("the two that ask Cloudflare: out of the handlers' lock, one at a time", SlowReads.ACTIONS.containsAll(List.of("install_check", "panel_door_check")));

        System.out.println("== The domain only of the panels, or shared ==");
        check("no site: only of the panels", !SystemInstall.shared("web1.example.net", List.of()));
        check("sites of other domains: only of the panels", !SystemInstall.shared("web1.example.net", List.of("example.org", "www.example.com")));
        check("the domain itself is a site: shared", SystemInstall.shared("web1.example.net", List.of("example.net")));
        check("another name of the domain is a site: shared", SystemInstall.shared("web1.example.net", List.of("shop.example.net")));
        check("  whatever the letters", SystemInstall.shared("web1.example.net", List.of("Shop.Example.NET")));
        check("a name that only ends alike: not shared", !SystemInstall.shared("web1.example.net", List.of("myexample.net")));
        check("the sites not known, no name: nothing said", !SystemInstall.shared("web1.example.net", null) && !SystemInstall.shared("", List.of("example.net")));

        System.out.println(failed == 0 ? "ALL OK" : failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
