package org.daemoxcp.web.system;

import java.util.List;

/**
 * The address guide (AddressGuide): from the facts and the goal, the steps in order, one "now" at most, and the
 * reasons a step waits. Logic only, without a network.
 *
 * <ol>
 *   <li>Towards IPv4 and IPv6, from a server with IPv4 only: the IPv6 address first, then the provider's firewall,
 *       then pf letting both in.</li>
 *   <li>Towards IPv4 only: pf refusing IPv6 before the AAAA records and the address go; never from a browser that
 *       comes in over IPv6.</li>
 *   <li>Towards IPv6 only: the names on IPv6 before pf refuses IPv4; pf only from IPv6; the provider removing IPv4
 *       only with SSH on IPv6; the leftovers only once IPv4 no longer goes out.</li>
 *   <li>A goal already reached; a confirmation of the names for another goal does not count.</li>
 * </ol>
 *
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.AddressGuideTest
 */
public class AddressGuideTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static final IpFamily.Family BOTH = IpFamily.Family.BOTH, V4 = IpFamily.Family.IPV4, V6 = IpFamily.Family.IPV6;

    /** A server: IPv4 and IPv6 as given, the rest as named. */
    static AddressGuide.Facts facts(boolean v4, boolean v4Out, boolean v6, boolean v6Out, boolean firewall, String names,
                                    IpFamily.Family family, IpFamily.Family via, boolean sshOnV6) {
        return new AddressGuide.Facts(v4, v4Out, v4, v6, v6Out, firewall, names, family, via, sshOnV6);
    }

    static String show(List<AddressGuide.Step> plan) {
        StringBuilder b = new StringBuilder();
        for (AddressGuide.Step s : plan) b.append(b.length() == 0 ? "" : ", ").append(s.id()).append('=').append(s.status());
        return b.toString();
    }

    static String status(List<AddressGuide.Step> plan, String id) {
        for (AddressGuide.Step s : plan) if (s.id().equals(id)) return s.status() + (s.blocked() == null ? "" : ":" + s.blocked());
        return "missing";
    }

    static long nows(List<AddressGuide.Step> plan) {
        return plan.stream().filter(s -> !s.status().equals("done") && !s.status().equals("next")).count();
    }

    public static void main(String[] args) {
        System.out.println("== 1. Towards IPv4 and IPv6 ==");
        var p = AddressGuide.plan(facts(true, true, false, false, false, "", BOTH, V4, false), AddressGuide.Goal.BOTH);
        check("from IPv4 only: the IPv6 address now, the rest later (" + show(p) + ")",
                status(p, "v4Address").equals("done") && status(p, "v6Address").equals("now")
                        && status(p, "v6Firewall").equals("next") && status(p, "familyBoth").equals("done") && nows(p) == 1);
        p = AddressGuide.plan(facts(true, true, true, true, false, "", V4, V4, false), AddressGuide.Goal.BOTH);
        check("IPv6 works, pf on IPv4 only: the provider's firewall now (yours), pf later (" + show(p) + ")",
                status(p, "v6Firewall").equals("now") && p.stream().anyMatch(s -> s.id().equals("v6Firewall") && s.who().equals("you"))
                        && status(p, "familyBoth").equals("next"));
        p = AddressGuide.plan(facts(true, true, true, true, true, "", V4, V4, false), AddressGuide.Goal.BOTH);
        check("firewall confirmed: pf letting both in, the panel's step", status(p, "familyBoth").equals("now"));
        p = AddressGuide.plan(facts(true, true, true, false, true, "", BOTH, V4, false), AddressGuide.Goal.BOTH);
        check("an IPv6 address that does not reach the internet is not done", status(p, "v6Address").equals("now"));

        System.out.println("\n== 2. Towards IPv4 only ==");
        p = AddressGuide.plan(facts(true, true, true, true, true, "", BOTH, V4, true), AddressGuide.Goal.V4);
        check("pf refusing IPv6 first (" + show(p) + ")", status(p, "familyV4").equals("now") && status(p, "namesV4").equals("next")
                && status(p, "v6AddressRemove").equals("next"));
        p = AddressGuide.plan(facts(true, true, true, true, true, "", BOTH, V6, true), AddressGuide.Goal.V4);
        check("  not from a browser that comes in over IPv6", status(p, "familyV4").equals("blocked:guide.blocked.viaV6"));
        p = AddressGuide.plan(facts(true, true, true, true, true, "", V4, V4, true), AddressGuide.Goal.V4);
        check("then the AAAA records (yours)", status(p, "namesV4").equals("now"));
        p = AddressGuide.plan(facts(true, true, true, true, true, "ipv4", V4, V4, true), AddressGuide.Goal.V4);
        check("then the address", status(p, "v6AddressRemove").equals("now"));
        p = AddressGuide.plan(facts(true, true, true, true, true, "ipv4", V4, V6, true), AddressGuide.Goal.V4);
        check("  not from IPv6 either", status(p, "v6AddressRemove").equals("blocked:guide.blocked.viaV6"));
        p = AddressGuide.plan(facts(true, true, false, false, false, "ipv4", V4, V4, true), AddressGuide.Goal.V4);
        check("all done: reached", AddressGuide.reached(p));

        System.out.println("\n== 3. Towards IPv6 only ==");
        p = AddressGuide.plan(facts(true, true, true, true, true, "", BOTH, V4, true), AddressGuide.Goal.V6);
        check("the names on IPv6 before pf (" + show(p) + ")", status(p, "namesV6").equals("now") && status(p, "familyV6").equals("next"));
        p = AddressGuide.plan(facts(true, true, true, true, true, "ipv6", BOTH, V4, true), AddressGuide.Goal.V6);
        check("pf refusing IPv4: not from a browser that comes in over IPv4", status(p, "familyV6").equals("blocked:guide.blocked.viaV4"));
        p = AddressGuide.plan(facts(true, true, true, true, true, "ipv6", BOTH, V6, true), AddressGuide.Goal.V6);
        check("  from IPv6: now", status(p, "familyV6").equals("now"));
        p = AddressGuide.plan(facts(true, true, true, true, true, "ipv6", BOTH, null, true), AddressGuide.Goal.V6);
        check("  from an SSH tunnel (no family): now", status(p, "familyV6").equals("now"));
        p = AddressGuide.plan(facts(true, true, true, true, true, "ipv6", V6, V6, false), AddressGuide.Goal.V6);
        check("the provider removing IPv4: not without SSH on IPv6", status(p, "v4Provider").equals("blocked:guide.blocked.sshV4"));
        p = AddressGuide.plan(facts(true, true, true, true, true, "ipv6", V6, V4, true), AddressGuide.Goal.V6);
        check("  not from IPv4", status(p, "v4Provider").equals("blocked:guide.blocked.viaV4"));
        p = AddressGuide.plan(facts(true, true, true, true, true, "ipv6", V6, V6, true), AddressGuide.Goal.V6);
        check("  from IPv6 with SSH on IPv6: now (yours)", status(p, "v4Provider").equals("now"));
        p = AddressGuide.plan(new AddressGuide.Facts(true, false, true, true, true, true, "ipv6", V6, V6, true), AddressGuide.Goal.V6);
        check("the provider removed it: the leftovers now", status(p, "v4Clean").equals("now"));
        p = AddressGuide.plan(new AddressGuide.Facts(false, false, false, true, true, true, "ipv6", V6, V6, true), AddressGuide.Goal.V6);
        check("nothing left: reached", AddressGuide.reached(p));
        check("the leftovers wait while IPv4 still goes out", "guide.blocked.v4Works".equals(AddressGuide.blocked(
                new AddressGuide.Facts(true, true, true, true, true, true, "ipv6", V6, V6, true), "v4Clean")));

        System.out.println("\n== 4. Other cases ==");
        p = AddressGuide.plan(facts(true, true, true, true, true, "ipv4", BOTH, V4, true), AddressGuide.Goal.V6);
        check("names confirmed for IPv4 do not count towards IPv6", status(p, "namesV6").equals("now"));
        p = AddressGuide.plan(facts(true, true, true, true, true, "", BOTH, V4, false), AddressGuide.Goal.BOTH);
        check("both already: reached", AddressGuide.reached(p));
        for (AddressGuide.Goal g : AddressGuide.Goal.values())
            check("goal " + g.key + " is the family of the same name", IpFamily.Family.of(g.key) != null);

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
