package org.daemoxcp.web.security;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.TreeSet;

/**
 * pf with the family the sites and the panel accept (IpFamily, 26/11/2026): the services' rule with the family, a
 * refusal at once on the other one, SSH never with a family, the panel's Cloudflare-only rule with the family too, and
 * the file recognised as the panel's whatever the family, so the choice can always change again.
 *
 * <ol>
 *   <li>The rules of each family.</li>
 *   <li>transform: from one family to another and back, the same text each time; someone else's rules still refused.</li>
 *   <li>On the VM (-De2e.vm=yes): the real pfctl -nvf accepts every file, and prints the refusal and SSH as written.</li>
 * </ol>
 *
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.security.PfFamilyTest [-De2e.vm=yes]
 */
public class PfFamilyTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static PfPolicy.Ports ports(List<Integer> ssh, List<Integer> services) {
        return new PfPolicy.Ports(new TreeSet<>(ssh), new TreeSet<>(services));
    }

    static long count(String text, String line) {
        return text.lines().filter(l -> l.trim().equals(line)).count();
    }

    public static void main(String[] args) throws Exception {
        PfPolicy.Ports p = ports(List.of(2222), List.of(80, 2096, 3306));
        String both = PfPolicy.render(p, -1, ""), v4 = PfPolicy.render(p, -1, "inet "), v6 = PfPolicy.render(p, -1, "inet6 ");

        System.out.println("== 1. The rules of each family ==");
        check("both: as before, no family, no refusal",
                both.equals(PfPolicy.render(p)) && !both.contains("block return in inet"));
        check("IPv4 only: the services over IPv4, IPv6 refused at once on the same ports",
                count(v4, "pass in inet proto tcp to port { 80, 443, 2096, 3306 } keep state") == 1
                        && count(v4, "block return in inet6 proto tcp to port { 80, 443, 2096, 3306 }") == 1);
        check("IPv6 only: the other way round",
                count(v6, "pass in inet6 proto tcp to port { 80, 443, 2096, 3306 } keep state") == 1
                        && count(v6, "block return in inet proto tcp to port { 80, 443, 2096, 3306 }") == 1);
        for (String f : List.of(v4, v6))
            check("  SSH without a family, never refused (" + (f == v4 ? "IPv4" : "IPv6") + ")",
                    count(f, "pass in proto tcp to port { 22, 2222 } flags any keep state (max 1000, sloppy, tcp.opening 86400)") == 1 && !f.contains("block return in inet proto tcp to port { 22")
                            && !f.contains("block return in inet6 proto tcp to port { 22"));
        check("  the refusal after the rule it limits (pf: the last rule that matches wins)",
                v4.indexOf("block return in inet6 proto tcp") > v4.indexOf("pass in inet proto tcp to port"));
        String cf6 = PfPolicy.render(p, 2096, "inet6 ");
        check("the panel only from Cloudflare, over IPv6 only: its rule with the family, the refusal covers it",
                count(cf6, "pass in inet6 proto tcp from " + PfPolicy.TABLE + " to port { 2096 } keep state") == 1
                        && count(cf6, "pass in inet6 proto tcp to port { 80, 443, 3306 } keep state") == 1
                        && count(cf6, "block return in inet proto tcp to port { 80, 443, 2096, 3306 }") == 1);

        System.out.println("\n== 2. From one family to another ==");
        check("IPv4 only, a second time: the same text", v4.equals(PfPolicy.transform(v4, p, -1, "inet ")));
        check("IPv4 only -> IPv6 only -> both -> IPv4 only", v6.equals(PfPolicy.transform(v4, p, -1, "inet6 "))
                && both.equals(PfPolicy.transform(v6, p, -1, "")) && v4.equals(PfPolicy.transform(both, p, -1, "inet ")));
        check("with Cloudflare's rule too", cf6.equals(PfPolicy.transform(PfPolicy.render(p, 2096, "inet "), p, 2096, "inet6 ")));
        check("someone else's rule is still not the panel's", PfPolicy.transform(v4 + "pass in inet proto tcp to port 8080\n", p, -1, "inet ") == null
                && PfPolicy.transform(v4 + "block return in inet6 proto udp to port 53\n", p, -1, "inet ") == null);

        if ("yes".equals(System.getProperty("e2e.vm"))) {
            System.out.println("\n== 3. The real pfctl (syntax only) ==");
            Path f = Files.createTempFile("pffamily", ".conf");
            try {
                for (String[] c : new String[][]{{"IPv4 only", v4, "inet6"}, {"IPv6 only", v6, "inet"}}) {
                    Files.writeString(f, c[1]);
                    Process pr = new ProcessBuilder("/sbin/pfctl", "-nvf", f.toString()).redirectErrorStream(true).start();
                    String out = new String(pr.getInputStream().readAllBytes());
                    int rc = pr.waitFor();
                    check(c[0] + ": pfctl -nf accepts it", rc == 0);
                    check("  it prints the refusal of " + c[2] + " on https and the panel, SSH still without a family",
                            out.contains("block return in " + c[2] + " proto tcp from any to any port = https")
                                    && out.contains("block return in " + c[2] + " proto tcp from any to any port = 2096")
                                    && out.contains("pass in proto tcp from any to any port = ssh flags any keep state (")
                                    && PfPolicy.letsIn(out, 2096) && PfPolicy.letsIn(out, 22));
                    if (rc != 0) System.out.println(out);
                }
            } finally {
                Files.deleteIfExists(f);
            }
        }

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
