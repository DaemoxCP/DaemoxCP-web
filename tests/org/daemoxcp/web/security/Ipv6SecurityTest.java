package org.daemoxcp.web.security;

import java.util.List;
import java.util.TreeSet;

/**
 * IPv6 in the panel's protections (26/11/2026), without network.
 *
 * <ol>
 *   <li>The limits "per address" count an IPv6 /64 as one: whoever has an IPv6 address has its whole /64.</li>
 *   <li>pf: the metadata service blocked at its IPv6 address too, the DHCPv6 replies let in, and a pf.conf written
 *       before is rewritten without the old rule twice.</li>
 *   <li>The panel's certificate is valid for ::1 too.</li>
 * </ol>
 *
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.security.Ipv6SecurityTest
 */
public class Ipv6SecurityTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static long count(String text, String line) {
        return text.lines().filter(l -> l.trim().equals(line)).count();
    }

    public static void main(String[] args) {
        System.out.println("== 1. Limits per address, IPv6 as a /64 ==");
        check("two addresses of the same IPv6 /64 are one client",
                LoginCodes.client("2001:db8:1:2::aa").equals(LoginCodes.client("2001:db8:1:2:ffff:ffff:ffff:ffff")));
        check("  another /64 is another client", !LoginCodes.client("2001:db8:1:2::aa").equals(LoginCodes.client("2001:db8:1:3::aa")));
        check("IPv4: the address itself (a /24 is many clients)", !LoginCodes.client("198.51.100.7").equals(LoginCodes.client("198.51.100.8"))
                && LoginCodes.client("198.51.100.7").equals(LoginCodes.client("::ffff:198.51.100.7")));
        check("a name is never looked up in the DNS", LoginCodes.client("example.com").startsWith("?:") && LoginCodes.subnet("example.com").startsWith("?:"));
        LoginCodes.resetLimits();
        boolean allowed = true;
        for (int i = 0; i < 10; i++) allowed &= LoginCodes.allow("stepup-verify-ip:" + LoginCodes.client("2001:db8:1:2::" + Integer.toHexString(i + 1)), 10, 900_000);
        boolean eleventh = LoginCodes.allow("stepup-verify-ip:" + LoginCodes.client("2001:db8:1:2::ff"), 10, 900_000);
        check("ten attempts from ten addresses of one /64, then the eleventh from a new one is refused", allowed && !eleventh);
        LoginCodes.resetLimits();

        System.out.println("\n== 2. pf ==");
        PfPolicy.Ports p = new PfPolicy.Ports(new TreeSet<>(List.of(22)), new TreeSet<>(List.of(80, 443, 2096)));
        String now = PfPolicy.render(p);
        check("the metadata service for root only, at 169.254.169.254 and fd00:ec2::254", count(now, PfPolicy.METADATA_RULE) == 1
                && PfPolicy.METADATA_RULE.contains("169.254.169.254") && PfPolicy.METADATA_RULE.contains("fd00:ec2::254"));
        check("the DHCPv6 replies let in (547 to 546), as the DHCP ones (67 to 68)", count(now, PfPolicy.DHCPV6_RULE) == 1
                && count(now, "pass in inet proto udp from port 67 to port 68") == 1);
        String before = now.replace(PfPolicy.METADATA_RULE, PfPolicy.METADATA_RULE_IPV4).replace(PfPolicy.DHCPV6_RULE + "\n", "");
        String next = PfPolicy.transform(before, p);
        check("a pf.conf written before: recognised, the old metadata rule gone, the new one and DHCPv6 once",
                next != null && count(next, PfPolicy.METADATA_RULE_IPV4) == 0 && count(next, PfPolicy.METADATA_RULE) == 1
                        && count(next, PfPolicy.DHCPV6_RULE) == 1);
        check("  SSH's rule exactly as before", next != null && count(next, "pass in proto tcp to port { 22 } flags any keep state (max 1000, sloppy, tcp.opening 86400)") == 1);

        System.out.println("\n== 3. The panel's certificate ==");
        check("valid for ::1 too, besides 127.0.0.1 and localhost", PanelCertificate.san("panel.example.com").equals("DNS:panel.example.com,DNS:localhost,IP:127.0.0.1,IP:::1"));
        check("  an IPv6 panel address goes as IP:, ::1 not twice", PanelCertificate.san("::1").equals("IP:::1,DNS:localhost,IP:127.0.0.1")
                && PanelCertificate.san("2001:db8::10").startsWith("IP:2001:db8::10,"));

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
