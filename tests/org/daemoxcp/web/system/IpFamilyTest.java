package org.daemoxcp.web.system;

import org.daemoxcp.web.Main;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.db.DatabaseManager;

import java.util.List;

/**
 * The family the sites and the panel accept (IpFamily): what the server must have for a choice, the warnings, the
 * family of a connection, the check of pf in the kernel, and the choice itself with pf faked: saved only when pf shows
 * it, the previous one back when it does not. On a simulated FreeBSD, the addresses follow the family: IPv6 is not
 * removed while the sites accept IPv6 only, IPv4 is not cleaned while they accept IPv4 only.
 *
 *   (D=$(mktemp -d) && mkdir $D/database && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.system.IpFamilyTest)
 */
public class IpFamilyTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static final IpFamily.Family BOTH = IpFamily.Family.BOTH, V4 = IpFamily.Family.IPV4, V6 = IpFamily.Family.IPV6;

    public static void main(String[] args) throws Exception {
        System.out.println("== 1. What the server must have ==");
        IpFamily.Network only4 = new IpFamily.Network(true, false), only6 = new IpFamily.Network(false, true), both = new IpFamily.Network(true, true);
        check("IPv4 only needs IPv4", IpFamily.missingNetwork(V4, only6) != null && IpFamily.missingNetwork(V4, only4) == null);
        check("IPv6 only needs IPv6", "server.ipf.noIpv6".equals(IpFamily.missingNetwork(V6, only4)) && IpFamily.missingNetwork(V6, only6) == null);
        check("both needs at least one", IpFamily.missingNetwork(BOTH, only4) == null && IpFamily.missingNetwork(BOTH, both) == null
                && "server.ipf.noNetwork".equals(IpFamily.missingNetwork(BOTH, new IpFamily.Network(false, false))));

        System.out.println("\n== 2. The family of a connection ==");
        check("IPv4, IPv4 seen from an IPv6 socket, IPv6 with a zone",
                IpFamily.connectionFamily("192.0.2.7") == V4 && IpFamily.connectionFamily("::ffff:192.0.2.7") == V4
                        && IpFamily.connectionFamily("2001:db8::7") == V6 && IpFamily.connectionFamily("fe80::1%vtnet0") == V6);
        check("the loopback (an SSH tunnel) and garbage: none",
                IpFamily.connectionFamily("127.0.0.1") == null && IpFamily.connectionFamily("::1") == null
                        && IpFamily.connectionFamily("panel.example.com") == null && IpFamily.connectionFamily(null) == null);

        System.out.println("\n== 3. The warnings ==");
        check("closing the family this page comes in over says so",
                IpFamily.warnings(V6, V4, false).contains(I18n.tr("server.ipf.warnYouV4"))
                        && IpFamily.warnings(V4, V6, false).contains(I18n.tr("server.ipf.warnYouV6"))
                        && !IpFamily.warnings(V4, V4, false).contains(I18n.tr("server.ipf.warnYouV4")));
        check("IPv6 only: IPv4 visitors, and Cloudflare's A records",
                IpFamily.warnings(V6, V6, false).containsAll(List.of(I18n.tr("server.ipf.warnV6Only"), I18n.tr("server.ipf.warnCloudflare"))));
        check("the panel behind Cloudflare, with one family only", IpFamily.warnings(V4, V4, true).contains(I18n.tr("server.ipf.warnPanelCloudflare"))
                && !IpFamily.warnings(BOTH, V4, true).contains(I18n.tr("server.ipf.warnPanelCloudflare")));
        check("back to both from the same family: nothing to confirm", IpFamily.warnings(BOTH, V4, false).isEmpty());

        System.out.println("\n== 4. pf in the kernel ==");
        String r4 = "pass in inet proto tcp from any to any port = https flags S/SA keep state\n"
                + "block return in inet6 proto tcp from any to any port = https\n";
        String r6 = "pass in inet6 proto tcp from any to any port = https flags S/SA keep state\n"
                + "block return in inet proto tcp from any to any port = https\n";
        String rBoth = "pass in proto tcp from any to any port = https flags S/SA keep state\n";
        check("IPv4 only: IPv6 refused, not IPv4", IpFamily.inKernel(V4, r4) && !IpFamily.inKernel(V4, r6) && !IpFamily.inKernel(V4, rBoth));
        check("IPv6 only: IPv4 refused, not IPv6", IpFamily.inKernel(V6, r6) && !IpFamily.inKernel(V6, r4));
        check("both: no refusal (no rules at all let both in too)", IpFamily.inKernel(BOTH, rBoth) && !IpFamily.inKernel(BOTH, r4)
                && !IpFamily.inKernel(BOTH, r6) && IpFamily.inKernel(BOTH, null));
        check("  no rules at all is not one family only", !IpFamily.inKernel(V4, null) && !IpFamily.inKernel(V6, ""));

        System.out.println("\n== 5. The choice, pf faked ==");
        Main.dbManager = new DatabaseManager();
        if (Main.dbManager.check_tables() < 2) { Main.dbManager.create_tables(); Main.dbManager.insert_data_default(); }
        var savedNetwork = IpFamily.network;
        var savedPf = IpFamily.pf;
        var savedRules = IpFamily.rules;
        var savedCf = IpFamily.panelViaCloudflare;
        int[] pfRuns = {0};
        String[] kernel = {rBoth};
        try {
            IpFamily.network = () -> both;
            IpFamily.panelViaCloudflare = () -> false;
            // pf as the real one: the rules follow the saved choice
            IpFamily.pf = () -> {
                pfRuns[0]++;
                IpFamily.Family c = IpFamily.chosen();
                kernel[0] = c == V4 ? r4 : c == V6 ? r6 : rBoth;
            };
            IpFamily.rules = () -> kernel[0];
            check("no choice yet: both, and pf without a family", IpFamily.chosen() == null && IpFamily.effective() == BOTH && IpFamily.pfKeyword().isEmpty());

            IpFamily.Outcome o = IpFamily.choose(V4, false, "2001:db8::7");
            check("IPv4 only from IPv6: first the warnings, nothing saved, pf not touched",
                    o.confirm() && !o.done() && IpFamily.chosen() == null && pfRuns[0] == 0);
            o = IpFamily.choose(V4, true, "2001:db8::7");
            check("  confirmed: saved, pf written, in the kernel", o.done() && IpFamily.chosen() == V4 && IpFamily.pfKeyword().equals("inet ") && pfRuns[0] == 1);

            IpFamily.network = () -> only4;
            o = IpFamily.choose(V6, true, "192.0.2.7");
            check("IPv6 only without IPv6: refused, the choice stays", !o.done() && o.error() != null && IpFamily.chosen() == V4 && pfRuns[0] == 1);
            IpFamily.network = () -> both;

            IpFamily.pf = () -> pfRuns[0]++;   // a pf.conf the panel does not write: the kernel never changes
            kernel[0] = r4;
            o = IpFamily.choose(BOTH, true, null);
            check("pf does not show it: refused, the previous choice back, pf written again with it",
                    !o.done() && IpFamily.chosen() == V4 && pfRuns[0] == 3);

            IpFamily.pf = () -> {
                pfRuns[0]++;
                IpFamily.Family c = IpFamily.chosen();
                kernel[0] = c == V4 ? r4 : c == V6 ? r6 : rBoth;
            };
            o = IpFamily.choose(BOTH, false, "192.0.2.7");
            check("back to both: no warning to confirm, done", o.done() && IpFamily.effective() == BOTH && IpFamily.pfKeyword().isEmpty());
            check("a family that does not exist: refused", !IpFamily.choose(null, true, null).done());

            System.out.println("\n== 6. The addresses follow the family, on a simulated FreeBSD ==");
            java.nio.file.Path tmp = java.nio.file.Files.createTempDirectory("ip-family");
            var savedRunner = ServerAddresses.runner;
            var savedProbe = ServerAddresses.probe;
            var savedRc = ServerAddresses.rcConf;
            var savedState = ServerAddresses.stateFile;
            var savedWork = ServerAddresses.workDir;
            try {
                ServerAddresses.rcConf = tmp.resolve("rc.conf");
                ServerAddresses.stateFile = tmp.resolve("server-addresses.json");
                ServerAddresses.workDir = tmp.resolve("work");
                java.nio.file.Files.writeString(ServerAddresses.rcConf, "ifconfig_vtnet0_ipv6=\"inet6 2a01:4f8:c012:abcd::1 prefixlen 64\"\n");
                ServerAddressesTest.FakeBsd bsd = new ServerAddressesTest.FakeBsd();
                bsd.v6.add("2a01:4f8:c012:abcd::1");
                bsd.route6 = "fe80::1%vtnet0";
                bsd.tentativePolls = 0;
                bsd.rc.put("ifconfig_vtnet0_ipv6", "inet6 2a01:4f8:c012:abcd::1 prefixlen 64");
                ServerAddresses.runner = bsd;
                ServerAddresses.probe = family -> family.equals("ipv6");
                Main.dbManager.saveSetting(IpFamily.SETTING, "ipv6");
                ServerAddresses.Result r = ServerAddresses.removeIpv6();
                check("IPv6 only: removing IPv6 refused (" + r.message() + "), the address and the route still there",
                        !r.ok() && "server.addr.familyV6Only".equals(r.message()) && bsd.v6.size() == 1 && bsd.route6 != null);
                Main.dbManager.saveSetting(IpFamily.SETTING, "ipv4");
                r = ServerAddresses.cleanIpv4();
                check("IPv4 only: cleaning IPv4 refused (" + r.message() + "), IPv4 still there",
                        !r.ok() && "server.addr.familyV4Only".equals(r.message()) && bsd.v4.size() == 1 && bsd.route4 != null);
            } finally {
                ServerAddresses.runner = savedRunner;
                ServerAddresses.probe = savedProbe;
                ServerAddresses.rcConf = savedRc;
                ServerAddresses.stateFile = savedState;
                ServerAddresses.workDir = savedWork;
                try (var w = java.nio.file.Files.walk(tmp)) { w.sorted(java.util.Comparator.reverseOrder()).forEach(x -> x.toFile().delete()); }
            }
        } finally {
            IpFamily.network = savedNetwork;
            IpFamily.pf = savedPf;
            IpFamily.rules = savedRules;
            IpFamily.panelViaCloudflare = savedCf;
            Main.dbManager.saveSetting(IpFamily.SETTING, "");
        }

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
