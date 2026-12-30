package org.daemoxcp.web.system;


import java.io.IOException;
import java.io.PrintStream;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

/**
 * The bans by hand (AddressBans, 28/12/2026) with a file, a clock and a pf of the test's own: what is banned is in the
 * file, in pf and refused by the panel, for as long as it was asked and not a second less.
 *
 * With pf itself: AddressBansLiveTest.
 *
 * java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.AddressBansTest
 */
public class AddressBansTest {

    static int failed = 0, done = 0;
    static final PrintStream OUT = System.out;

    static void check(String what, boolean ok) {
        done++;
        OUT.println((ok ? "  OK   " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static final List<String> LOADED = new ArrayList<>(), ASKED = new ArrayList<>();
    static Instant now = Instant.parse("2026-12-28T10:00:00Z");
    static String pfSays = null;
    /** The addresses in the table of the test's pf; null: it has no rule of ours. */
    static List<String> kernel = null;

    /** The addresses of a text of rules, as pf would keep them. */
    static List<String> table(String rules) {
        return rules.isEmpty() ? null : List.of(rules.substring(rules.indexOf('{') + 1, rules.indexOf('}')).strip().split(", "));
    }

    static String last() { return LOADED.isEmpty() ? null : LOADED.getLast(); }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("bans");
        AddressBans.file = dir.resolve("banned-by-hand.list");
        AddressBans.clock = () -> now;
        AddressBans.pf = rules -> {
            if (pfSays == null) {
                LOADED.add(rules);
                kernel = table(rules);
            }
            return pfSays;
        };
        AddressBans.held = () -> kernel;
        AddressBans.pfctl = arguments -> { ASKED.add(String.join(" ", arguments)); return ""; };
        BannedAddresses.file = dir.resolve("banned-addresses");
        Fail2ban.jailLocal = dir.resolve("jail.local");
        LoginGuard.sshPorts = () -> new TreeSet<>(List.of(22));

        OUT.println("\n== A server where nobody is banned by hand ==");
        AddressBans.refresh(false);
        AddressBans.refresh(false);
        check("pf is not asked for anything, and no file is written", LOADED.isEmpty() && !Files.exists(AddressBans.file));

        OUT.println("\n== A ban ==");
        check("nobody at first", AddressBans.list().isEmpty() && !BannedAddresses.isBanned("203.0.113.5"));
        check("banned for an hour", AddressBans.add("203.0.113.5", 3600, "tries every night") == null);
        check("in the file, only root's", Files.readString(AddressBans.file).contains("\n203.0.113.5  # until 2026-12-28T11:00:00Z; since 2026-12-28T10:00:00Z; tries every night\n")
                && PosixFilePermissions.toString(Files.getPosixFilePermissions(AddressBans.file)).equals("rw-------"));
        check("the file says how to change it by hand", Files.readString(AddressBans.file).startsWith("# ") && Files.readString(AddressBans.file).contains("add a line"));
        check("in pf, every port, SSH too: the jail says nothing else", last().equals("table <daemoxcp_by_hand> persist { 203.0.113.5 }\nblock drop in quick from <daemoxcp_by_hand>\n"));
        check("its connections are closed", ASKED.equals(List.of("-k 203.0.113.5")));
        check("refused by the panel at once, without waiting for its next look", BannedAddresses.isBanned("203.0.113.5") && BannedAddresses.of("203.0.113.5").byHand());
        check("and not the one beside it", !BannedAddresses.isBanned("203.0.113.6"));
        Files.writeString(BannedAddresses.file, "198.51.100.66\n");
        BannedAddresses.changed();
        check("fail2ban's addresses beside the ones by hand", BannedAddresses.isBanned("198.51.100.66") && !BannedAddresses.of("198.51.100.66").byHand() && BannedAddresses.isBanned("203.0.113.5"));
        String told = BannedAddresses.fileText();
        List<BannedAddresses.Entry> read = BannedAddresses.parse(told);
        check("the web part gets both, and which is which", read.size() == 2 && !read.get(0).byHand() && read.get(1).byHand() && read.get(1).address().equals("203.0.113.5"));
        Files.writeString(BannedAddresses.file, "198.51.100.66");
        check("  also when fail2ban's file has no newline at its end", BannedAddresses.parse(BannedAddresses.fileText()).size() == 2);

        OUT.println("\n== Another time, another address, a network ==");
        AddressBans.add("203.0.113.5", 0, "");
        check("the same address again: one ban, for ever", AddressBans.list().size() == 1 && AddressBans.list().getFirst().until() == null);
        AddressBans.add("2001:db8:1:2::/64", 60, "");
        check("an IPv6 network, in pf's table and refused whole", last().contains("{ 203.0.113.5, 2001:db8:1:2::/64 }") && BannedAddresses.isBanned("2001:db8:1:2:9::9") && !BannedAddresses.isBanned("2001:db8:1:3::9"));
        AddressBans.add("192.0.2.0/24", 120, "");
        check("an IPv4 network", BannedAddresses.isBanned("192.0.2.200"));

        OUT.println("\n== The end of a ban ==");
        now = now.plusSeconds(59);
        int before = LOADED.size();
        AddressBans.refresh(false);
        check("a second before, nothing changes", AddressBans.list().size() == 3 && LOADED.size() == before);
        now = now.plusSeconds(1);
        check("at its second the panel lets it in, even before the look", AddressBans.list().size() == 2);
        AddressBans.refresh(false);
        check("the look takes it out of pf and of the file", !last().contains("2001:db8") && !Files.readString(AddressBans.file).contains("2001:db8"));
        now = now.plusSeconds(60);
        AddressBans.refresh(false);
        check("the next one too, the one for ever stays", AddressBans.list().size() == 1 && last().contains("{ 203.0.113.5 }"));
        check("taken away by hand", AddressBans.remove("203.0.113.5") && AddressBans.list().isEmpty());
        check("with nobody left, no rule stays", last().isEmpty());
        BannedAddresses.changed();
        check("and the panel lets it in", !BannedAddresses.isBanned("203.0.113.5"));
        check("one that is not there", !AddressBans.remove("203.0.113.5"));

        OUT.println("\n== The file changed by hand ==");
        Files.writeString(AddressBans.file, "203.0.113.8\n203.0.113.300 # wrong\n");
        AddressBans.refresh(false);
        check("a line added counts", AddressBans.list().size() == 1 && BannedAddresses.isBanned("203.0.113.8") && last().contains("203.0.113.8"));
        check("a line that is no address is said", AddressBans.strange().equals(List.of("203.0.113.300 # wrong")));
        check("  and made a comment, the line beside it as it was", Files.readString(AddressBans.file).equals("203.0.113.8\n# not a ban, left out: 203.0.113.300 # wrong\n"));
        AddressBans.refresh(false);
        check("  still said at the next look, nothing written again", AddressBans.strange().size() == 1 && Files.readString(AddressBans.file).startsWith("203.0.113.8\n# not a ban"));
        AddressBans.add("203.0.113.9", 60, "");
        check("a ban from the page leaves both lines as they are", Files.readString(AddressBans.file).startsWith("203.0.113.8\n# not a ban, left out: 203.0.113.300 # wrong\n203.0.113.9  # until "));
        Files.write(AddressBans.file, "# perch\u00e9\n203.0.113.8\n".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
        AddressBans.add("203.0.113.9", 60, "");
        check("bytes that are not UTF-8 stay as they are", new String(Files.readAllBytes(AddressBans.file), java.nio.charset.StandardCharsets.ISO_8859_1).startsWith("# perch\u00e9\n203.0.113.8\n203.0.113.9  # "));
        Files.writeString(AddressBans.file, "");
        AddressBans.refresh(false);
        check("the file emptied frees everybody", AddressBans.list().isEmpty() && last().isEmpty());
        Path elsewhere = Files.createDirectories(dir.resolve("theirs")).resolve("other");
        Files.writeString(elsewhere, "203.0.113.50\n");
        Files.delete(AddressBans.file);
        Files.createSymbolicLink(AddressBans.file, elsewhere);
        AddressBans.refresh(false);
        check("a link in its place is somebody's own list: it counts", AddressBans.list().size() == 1 && AddressBans.list().get(0).address().equals("203.0.113.50"));
        AddressBans.add("203.0.113.51", 60, "");
        check("  a ban from the page goes in their file, and the link stays", Files.isSymbolicLink(AddressBans.file) && Files.readString(elsewhere).startsWith("203.0.113.50\n203.0.113.51  # until "));
        Files.setPosixFilePermissions(elsewhere.getParent(), java.nio.file.attribute.PosixFilePermissions.fromString("rwxrwxrwx"));
        before = LOADED.size();
        String said = "";
        try { AddressBans.refresh(false); } catch (IOException e) { said = e.getMessage(); }
        check("  in a folder where anybody can put another: not read, the bans stay (" + said + ")", said.contains("is not root's alone") && AddressBans.list().size() == 2 && LOADED.size() == before);
        Files.delete(AddressBans.file);

        OUT.println("\n== When pf does not follow ==");
        AddressBans.add("203.0.113.5", 0, "");
        before = LOADED.size();
        AddressBans.refresh(false);
        check("already there: not loaded again", LOADED.size() == before);
        kernel = null;
        AddressBans.refresh(false);
        check("pf lost it (a restart, a flush): put back at the next look", LOADED.size() == before + 1);
        kernel = List.of();
        AddressBans.refresh(false);
        check("the rule there with its table emptied: put back too", LOADED.size() == before + 2 && kernel.equals(List.of("203.0.113.5")));
        kernel = List.of("203.0.113.5", "203.0.113.99");
        AddressBans.refresh(false);
        check("an address more than the list's: put back too", LOADED.size() == before + 3 && kernel.equals(List.of("203.0.113.5")));
        pfSays = "pfctl: /dev/pf: No such file or directory";
        AddressBans.add("203.0.113.6", 0, "");
        check("pf off: the panel refuses it all the same", BannedAddresses.isBanned("203.0.113.6"));
        pfSays = null;
        AddressBans.refresh(false);
        check("pf on again: loaded at the next look", last().contains("203.0.113.6"));

        OUT.println("\n== SSH left out ==");
        TreeSet<Integer> ssh = new TreeSet<>(List.of(22));
        String rules = AddressBans.rules(List.of("203.0.113.5"), ssh);
        check("every TCP port but 22, and what is not TCP", rules.equals("table <daemoxcp_by_hand> persist { 203.0.113.5 }\n"
                + "block drop in quick proto tcp from <daemoxcp_by_hand> to any port { 1:21, 23:65535 }\n"
                + "block drop in quick proto { udp, icmp, icmp6 } from <daemoxcp_by_hand>\n"));
        check("no address, no rule", AddressBans.rules(List.of(), ssh).isEmpty());

        OUT.println("\n== The list in the web part ==");
        String[] answer = {"203.0.113.5 # by hand\n198.51.100.66\n"};
        long[] slow = {0};
        BannedAddresses.remote = () -> {
            try { Thread.sleep(slow[0]); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            return answer[0];
        };
        BannedAddresses.forget();
        BannedAddresses.preload();
        check("as the root part says it", BannedAddresses.isBanned("203.0.113.5") && BannedAddresses.of("203.0.113.5").byHand() && !BannedAddresses.of("198.51.100.66").byHand());
        answer[0] = "198.51.100.66\n";
        Thread.sleep(2100);
        check("the first request after a ban's end is judged by the list of now", !BannedAddresses.isBanned("203.0.113.5"));
        answer[0] = "203.0.113.5 # by hand\n198.51.100.66\n";
        check("within two seconds the list is not asked again", !BannedAddresses.isBanned("203.0.113.5"));
        BannedAddresses.changed();
        check("but after a change it is, at the next request", BannedAddresses.isBanned("203.0.113.5"));
        answer[0] = null;
        Thread.sleep(2100);
        check("a root part that does not answer leaves the list as it was", BannedAddresses.isBanned("198.51.100.66"));
        answer[0] = "";
        slow[0] = 1500;
        Thread.sleep(2100);
        long from = System.nanoTime();
        boolean still = BannedAddresses.isBanned("198.51.100.66");
        long waited = (System.nanoTime() - from) / 1_000_000;
        check("a slow one holds a request a moment only (" + waited + " ms), with the list of before", still && waited < 1000);
        from = System.nanoTime();
        BannedAddresses.isBanned("198.51.100.66");
        check("and nobody after it", (System.nanoTime() - from) / 1_000_000 < 100);
        boolean on = true;
        for (int i = 0; i < 50 && on; i++) {   // 1.5 s, or more on a machine with much to do
            Thread.sleep(200);
            on = BannedAddresses.isBanned("198.51.100.66");
        }
        check("its answer counts when it comes", !on);
        check("a mapped IPv4 address is the IPv4 one", InetAddress.ofLiteral("::ffff:203.0.113.5").getAddress().length == 4);

        OUT.println(failed == 0 ? "\nALL OK (" + done + " checks)" : "\n" + failed + " FAILED of " + done);
        System.exit(failed == 0 ? 0 : 1);
    }
}
