package org.daemoxcp.web.system;

import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import org.daemoxcp.web.util.Shell;

/**
 * The bans by hand (AddressBans) with FreeBSD's own pf, in an anchor of the test's own: what pfctl really holds after a
 * ban, a flush, an emptied table and the last ban's end (28/12/2026). The first version asked pfctl for two flushes in
 * one command, and pfctl did only the last: the rule stayed for ever, with its table empty, and the look every twenty
 * seconds, which saw the rule, never put the addresses back.
 *
 * Addresses of the documentation's networks only, no real file, no real anchor. Without root or without pf: skipped.
 *
 * java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.AddressBansLiveTest
 */
public class AddressBansLiveTest {

    static int failed = 0, done = 0;
    static final PrintStream OUT = System.out;

    static void check(String what, boolean ok) {
        done++;
        OUT.println((ok ? "  OK   " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static String pfctl(String... arguments) {
        return AddressBans.pfctl.apply(arguments).strip();
    }

    static boolean holds(String... addresses) {
        List<String> there = AddressBans.held.get();
        return there != null && Set.copyOf(there).equals(Set.of(addresses));
    }

    public static void main(String[] args) throws Exception {
        if (!"root".equals(System.getProperty("user.name")) || !Files.isExecutable(Path.of("/sbin/pfctl"))
                || !Shell.run(java.time.Duration.ofSeconds(15), "/sbin/pfctl", "-s", "info").output().contains("Status: Enabled")) {
            OUT.println("SKIPPED: it needs root and pf on");
            return;
        }
        Path dir = Files.createTempDirectory("bans-live");
        AddressBans.anchor = "f2b/daemoxcp-try-" + ProcessHandle.current().pid();
        AddressBans.file = dir.resolve("banned-by-hand.list");
        BannedAddresses.file = dir.resolve("banned-addresses");
        Fail2ban.jailLocal = dir.resolve("jail.local");
        LoginGuard.sshPorts = () -> new TreeSet<>(List.of(22));
        Instant[] now = {Instant.parse("2026-12-28T10:00:00Z")};
        AddressBans.clock = () -> now[0];
        try {
            AddressBans.refresh(false);
            check("nobody banned: nothing in pf", AddressBans.held.get() == null && !pfctl("-s", "Anchors", "-v").contains(AddressBans.anchor));
            AddressBans.add("192.0.2.9", 60, "");
            AddressBans.add("2001:db8:77::5", 0, "");
            AddressBans.add("198.51.100.0/24", 0, "");
            check("an address, an IPv6 /64 and a network", holds("192.0.2.9", "2001:db8:77::/64", "198.51.100.0/24"));

            pfctl("-a", AddressBans.anchor, "-F", "Tables");
            check("the table emptied by hand, the rule still there: nobody is blocked", !holds("192.0.2.9", "2001:db8:77::/64", "198.51.100.0/24"));
            AddressBans.refresh(false);
            check("  put back at the next look", holds("192.0.2.9", "2001:db8:77::/64", "198.51.100.0/24"));
            pfctl("-a", AddressBans.anchor, "-F", "rules");
            AddressBans.refresh(false);
            check("the rules taken away: put back too", holds("192.0.2.9", "2001:db8:77::/64", "198.51.100.0/24"));

            now[0] = now[0].plusSeconds(61);
            AddressBans.refresh(false);
            check("a ban over leaves pf, the others stay", holds("2001:db8:77::/64", "198.51.100.0/24"));
            AddressBans.remove("2001:db8:77::/64");
            AddressBans.remove("198.51.100.0/24");
            check("the last one ended: no rule and no table stay", AddressBans.held.get() == null
                    && pfctl("-a", AddressBans.anchor, "-sr").isEmpty() && pfctl("-a", AddressBans.anchor, "-sT").isEmpty());
        } finally {
            for (String what : List.of("rules", "Tables")) pfctl("-a", AddressBans.anchor, "-F", what);
        }
        OUT.println(failed == 0 ? "\nALL OK (" + done + " checks)" : "\n" + failed + " FAILED of " + done);
        System.exit(failed == 0 ? 0 : 1);
    }
}
