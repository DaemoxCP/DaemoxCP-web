package org.daemoxcp.web.system;

import org.json.JSONObject;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * MySQL from outside only from the MySQL page's list, and each site's user from this machine or open (29/11/2026,
 * security review, M6).
 *
 *  1. MysqlClients.parse: IPv4 and IPv6 addresses and networks in their canonical form; refused, never changed (r4):
 *     spaces, other characters, a bad address, a prefix too wide, a network with bits after its prefix (with its own
 *     address as the hint), an IPv4-mapped or zoned IPv6;
 *  2. the labels: letters, digits, single spaces, . _ -, 1 to 40, a letter or a digit first;
 *  3. add and remove: the list and pf's file (0600 and 0644), twice refused, an absent one refused, at most MAX; a
 *     hand-edited list cannot widen pf's table; the file written at the start, even empty;
 *  4. SiteMysqlHost: the host of a new user, and the statements that move one (RENAME USER, REQUIRE X509 when opened
 *     with the client certificate required, REQUIRE SSL when an X509 one comes back to this machine);
 *  5. names (19/12/2026): the shape of a name (lowercase, refused otherwise), resolved when added (none: refused),
 *     its addresses in pf's table once, a hand-edited name's addresses only single addresses, at most MAX_PER_NAME;
 *     resolved again: pf's table follows a change, nothing written while they stay the same (confirmed once an
 *     hour), a name that stops resolving keeps its addresses for KEPT and then loses them, and gets them back;
 *  6. everyone: pf's table every IPv4 and IPv6 address, the list kept, back to the list; "everyone" only as true;
 *  7. a resolver that hangs (19/12/2026): the DNS question is asked outside the lock, so the page's choice, add and
 *     remove answer at once while it waits; its late answer never undoes them (a name removed meanwhile stays removed,
 *     everyone chosen meanwhile stays chosen).
 *
 * Runs anywhere (its own files, pf never touched):
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.MysqlClientsTest
 */
public class MysqlClientsTest {

    private static int failures = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failures++;
    }

    static boolean is(String text, String canonical) {
        MysqlClients.Parsed p = MysqlClients.parse(text);
        return p.ok() && p.address().equals(canonical);
    }

    static boolean refused(String text, String key) {
        MysqlClients.Parsed p = MysqlClients.parse(text);
        return !p.ok() && p.error().equals("mysqlConf.clients.err." + key);
    }

    public static void main(String[] args) throws Exception {
        parse();
        labels();
        Path base = Files.createTempDirectory("mysql-clients");
        Path savedState = MysqlClients.state, savedTable = MysqlClients.tableFile;
        boolean savedPf = MysqlClients.touchPf;
        var savedResolver = MysqlClients.resolver;
        var savedClock = MysqlClients.clock;
        try {
            MysqlClients.state = base.resolve("mysql-clients.json");
            MysqlClients.tableFile = base.resolve("mysql-clients.list");
            MysqlClients.touchPf = false;
            list(base);
            Files.deleteIfExists(MysqlClients.state);
            names();
            Files.deleteIfExists(MysqlClients.state);
            everyone();
            Files.deleteIfExists(MysqlClients.state);
            hanging();
        } finally {
            MysqlClients.state = savedState;
            MysqlClients.tableFile = savedTable;
            MysqlClients.touchPf = savedPf;
            MysqlClients.resolver = savedResolver;
            MysqlClients.clock = savedClock;
            try (Stream<Path> s = Files.walk(base)) { s.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete()); }
        }
        hosts();
        System.out.println(failures == 0 ? "\nALL OK" : "\n" + failures + " CHECKS FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    static void parse() {
        System.out.println("== 1. Addresses and networks ==");
        check("an IPv4 address, and a network", is("203.0.113.5", "203.0.113.5") && is("203.0.113.0/24", "203.0.113.0/24")
                && is("10.0.0.0/8", "10.0.0.0/8") && is("203.0.113.5/32", "203.0.113.5"));
        check("an IPv6 address and a network, in their short lowercase form", is("2001:DB8::5", "2001:db8::5")
                && is("2001:0db8:0000:0000::1", "2001:db8::1") && is("2001:db8::/48", "2001:db8::/48") && is("2001:db8::5/128", "2001:db8::5"));
        check("nothing, a space at either end, letters beyond a-f, a zone: refused for their characters",
                refused("", "empty") && refused(" 203.0.113.5", "chars") && refused("203.0.113.5 ", "chars")
                && refused("DB.example.net", "chars") && refused("fe80::1%vtnet0", "chars"));
        check("not an address: 256, a leading zero, three parts, a bare word of a-f, an IPv4-mapped IPv6",
                refused("203.0.113.256", "address") && refused("203.0.113.05", "address") && refused("203.0.113", "address")
                && refused("abc", "address") && refused("::ffff:203.0.113.5", "address"));
        check("a prefix that is not a number, or too wide (all or half the internet)", refused("203.0.113.0/", "prefix")
                && refused("203.0.113.0/2a", "prefix") && refused("0.0.0.0/0", "prefixRange") && refused("10.0.0.0/7", "prefixRange")
                && refused("203.0.113.0/33", "prefixRange") && refused("::/0", "prefixRange") && refused("2001:db8::/15", "prefixRange"));
        MysqlClients.Parsed bits = MysqlClients.parse("203.0.113.5/24"), bits6 = MysqlClients.parse("2001:db8::5/48");
        check("a network with bits after its prefix: refused, its own address as the hint (" + bits.hint() + ", " + bits6.hint() + ")",
                !bits.ok() && bits.error().endsWith("hostBits") && bits.hint().equals("203.0.113.0/24")
                && !bits6.ok() && bits6.hint().equals("2001:db8::/48"));
    }

    /** What the fake DNS answers, by name; a name not in it has no address. */
    static final Map<String, List<String>> DNS = new HashMap<>();
    static Instant now = Instant.parse("2026-12-19T01:00:00Z");

    static String table() throws Exception {
        return Files.readString(MysqlClients.tableFile);
    }

    static void names() throws Exception {
        System.out.println("\n== 5. Names ==");
        check("a name: lowercase labels, at least two, the last one letters, 4 to 253 characters",
                MysqlClients.isName("home.example.net") && MysqlClients.isName("a.bc") && MysqlClients.isName("x-1.example.net")
                && MysqlClients.isName("a".repeat(63) + ".net") && MysqlClients.isName(("a".repeat(61) + ".").repeat(4) + "net"));
        check("not a name: one label, an IPv4 address, digits last, a dash at a label's end, uppercase, a dot at the end,"
                + " two dots, a label of 64, 254 in all, an underscore",
                !MysqlClients.isName("example") && !MysqlClients.isName("192.0.2.1") && !MysqlClients.isName("x.123")
                && !MysqlClients.isName("-a.example.net") && !MysqlClients.isName("a-.example.net") && !MysqlClients.isName("Home.example.net")
                && !MysqlClients.isName("home.example.net.") && !MysqlClients.isName("a..example.net")
                && !MysqlClients.isName("a".repeat(64) + ".net") && !MysqlClients.isName(("a".repeat(62) + ".").repeat(4) + "net")
                && !MysqlClients.isName("my_host.example.net") && !MysqlClients.isName(null));
        check("parse: a name as it is, an uppercase one refused for its characters (never lowercased)",
                is("home.example.net", "home.example.net") && refused("Home.example.net", "chars"));
        check("the real resolver leaves out what says nothing about a client: localhost gives no address",
                MysqlClients.lookUp("localhost").isEmpty());

        MysqlClients.resolver = n -> DNS.getOrDefault(n, List.of());
        MysqlClients.clock = () -> now;
        DNS.put("home.example.net", List.of("203.0.113.7", "2001:db8::7"));
        JSONObject added = MysqlClients.add("home.example.net", "home");
        MysqlClients.Entry e = MysqlClients.list().get(0);
        check("a name added: resolved now, its addresses and the time kept", added.optBoolean("success") && e.isName()
                && e.resolved().equals(List.of("203.0.113.7", "2001:db8::7")) && e.resolvedAt().equals("2026-12-19T01:00:00Z"));
        check("  pf's table: its addresses, not the name", table().endsWith("\n203.0.113.7\n2001:db8::7\n") && !table().contains("example"));
        check("a name with no address now: refused, said with the name, the list as it was",
                MysqlClients.add("none.example.net", "").optString("errorKey").endsWith("nameUnresolved")
                && MysqlClients.add("none.example.net", "").optString("hint").equals("none.example.net") && MysqlClients.list().size() == 1);
        MysqlClients.add("203.0.113.7", "same");
        check("an address that is also a name's: once in pf's table", table().split("203\\.0\\.113\\.7\n", -1).length == 2);
        check("  the twice rule holds for names too", MysqlClients.add("home.example.net", "").optString("errorKey").endsWith("twice"));

        String before = Files.readString(MysqlClients.state);
        now = now.plus(Duration.ofMinutes(5));
        check("resolved again, the same addresses within the hour: nothing said, nothing written",
                MysqlClients.refreshNames().isEmpty() && Files.readString(MysqlClients.state).equals(before));
        now = now.plus(Duration.ofHours(1));
        MysqlClients.refreshNames();
        check("  past the hour: confirmed (the time written), pf's table the same",
                MysqlClients.list().get(0).resolvedAt().equals(now.toString()) && table().endsWith("\n203.0.113.7\n2001:db8::7\n"));
        DNS.put("home.example.net", List.of("198.51.100.20"));
        String said = MysqlClients.refreshNames();
        check("an address changed: said (" + said + "), pf's table follows", said.contains("home.example.net now 198.51.100.20 (before: 203.0.113.7, 2001:db8::7)")
                && table().contains("\n198.51.100.20\n") && !table().contains("2001:db8::7"));

        Instant lastResolved = now;
        DNS.remove("home.example.net");
        now = now.plus(Duration.ofMinutes(5));
        check("it stops resolving: its addresses stay, the page told it did not resolve",
                MysqlClients.refreshNames().isEmpty() && MysqlClients.failing("home.example.net") && table().contains("\n198.51.100.20\n"));
        now = lastResolved.plus(MysqlClients.KEPT).minusSeconds(60);
        check("  still there a minute before " + MysqlClients.KEPT.toHours() + " hours", MysqlClients.refreshNames().isEmpty() && table().contains("\n198.51.100.20\n"));
        now = lastResolved.plus(MysqlClients.KEPT);
        said = MysqlClients.refreshNames();
        check("  at " + MysqlClients.KEPT.toHours() + " hours: removed from pf's table, said, the name kept in the list (" + said + ")",
                said.contains("home.example.net has not resolved since " + lastResolved) && !table().contains("198.51.100.20")
                && MysqlClients.list().stream().anyMatch(x -> x.address().equals("home.example.net") && x.resolved().isEmpty()));
        DNS.put("home.example.net", List.of("198.51.100.21"));
        MysqlClients.refreshNames();
        check("  it resolves again: its address back, no longer failing", table().contains("\n198.51.100.21\n") && !MysqlClients.failing("home.example.net"));

        StringBuilder many = new StringBuilder();
        for (int i = 1; i <= MysqlClients.MAX_PER_NAME + 4; i++) many.append(many.length() == 0 ? "" : ", ").append("\"192.0.2.").append(i).append('"');
        Files.writeString(MysqlClients.state, "{\"clients\": [{\"address\": \"hand.example.net\", \"label\": \"\", \"resolved\": [\"10.0.0.0/8\","
                + " \"other.example.net\", \"0.0.0.0/0\", " + many + "], \"resolvedAt\": \"not a time\"}], \"everyone\": \"yes\"}");
        MysqlClients.Entry hand = MysqlClients.list().get(0);
        check("a name edited by hand: single addresses only, at most " + MysqlClients.MAX_PER_NAME + ", a time that is not one left out;"
                + " \"everyone\" written as a word is not everyone", hand.resolved().size() == MysqlClients.MAX_PER_NAME
                && hand.resolved().stream().noneMatch(a -> a.contains("/") || a.contains("example")) && hand.resolvedAt().isEmpty()
                && !MysqlClients.everyone());
        DNS.clear();
    }

    static void everyone() throws Exception {
        System.out.println("\n== 6. Everyone ==");
        MysqlClients.add("203.0.113.0/24", "office");
        JSONObject on = MysqlClients.setEveryone(true);
        check("everyone: changed, pf's table every IPv4 and IPv6 address and nothing else, the list kept",
                on.optBoolean("success") && on.optBoolean("changed") && MysqlClients.everyone() && table().endsWith("\n0.0.0.0/0\n::/0\n")
                && !table().contains("203.0.113.0/24") && MysqlClients.list().size() == 1);
        check("  saved as true in the list's file", new JSONObject(Files.readString(MysqlClients.state)).get("everyone").equals(Boolean.TRUE));
        check("  again: nothing changed", !MysqlClients.setEveryone(true).optBoolean("changed"));
        MysqlClients.add("198.51.100.7", "");
        check("  an address added meanwhile: kept in the list, pf's table still everyone", MysqlClients.everyone() && MysqlClients.list().size() == 2
                && table().endsWith("\n0.0.0.0/0\n::/0\n"));
        Files.writeString(MysqlClients.tableFile, "stale\n");
        MysqlClients.ensureAtBoot();
        check("  at the start pf's file is written as everyone", table().endsWith("\n0.0.0.0/0\n::/0\n"));
        JSONObject off = MysqlClients.setEveryone(false);
        check("back to the list: pf's table its two entries, no longer every address", off.optBoolean("changed") && !MysqlClients.everyone()
                && table().endsWith("\n203.0.113.0/24\n198.51.100.7\n") && !table().contains("0.0.0.0/0"));
    }

    /** Done within 5 seconds, or null: the page waiting on the DNS would be the defect. */
    static <T> T soon(java.util.function.Supplier<T> what) {
        try {
            return CompletableFuture.supplyAsync(what).get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            return null;
        }
    }

    static void hanging() throws Exception {
        System.out.println("\n== 7. A resolver that hangs ==");
        CountDownLatch asked = new CountDownLatch(1), answer = new CountDownLatch(1);
        Map<String, List<String>> dns = new HashMap<>(Map.of("a.example.net", List.of("192.0.2.10"), "b.example.net", List.of("192.0.2.20")));
        MysqlClients.resolver = n -> dns.getOrDefault(n, List.of());
        MysqlClients.clock = () -> Instant.parse("2026-12-19T03:00:00Z");
        MysqlClients.add("a.example.net", "");
        MysqlClients.add("b.example.net", "");
        dns.put("a.example.net", List.of("192.0.2.11"));
        dns.put("b.example.net", List.of("192.0.2.21"));
        // From now on the resolver waits until it is told to answer.
        MysqlClients.resolver = n -> {
            asked.countDown();
            try { answer.await(30, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            return dns.getOrDefault(n, List.of());
        };
        CompletableFuture<String> refresh = CompletableFuture.supplyAsync(MysqlClients::refreshNames);
        check("the refresh is waiting on the DNS", asked.await(5, TimeUnit.SECONDS));
        JSONObject everyone = soon(() -> MysqlClients.setEveryone(true));
        check("  meanwhile everyone is chosen at once", everyone != null && everyone.optBoolean("changed"));
        JSONObject removed = soon(() -> MysqlClients.remove("b.example.net"));
        check("  meanwhile a name is removed at once", removed != null && removed.optBoolean("success"));
        JSONObject address = soon(() -> MysqlClients.add("198.51.100.9", ""));
        check("  meanwhile an address is added at once", address != null && address.optBoolean("success"));
        answer.countDown();
        String said = refresh.get(10, TimeUnit.SECONDS);
        List<MysqlClients.Entry> after = MysqlClients.list();
        check("its late answer: the name still there follows it, the removed one stays removed, the address added kept ("
                + said + ")", said.contains("a.example.net now 192.0.2.11") && !said.contains("b.example.net")
                && after.size() == 2 && after.get(0).resolved().equals(List.of("192.0.2.11"))
                && after.stream().noneMatch(e -> e.address().equals("b.example.net")) && after.get(1).address().equals("198.51.100.9"));
        check("  everyone chosen meanwhile stays chosen, pf's table still every address", MysqlClients.everyone()
                && table().endsWith("\n0.0.0.0/0\n::/0\n"));
    }

    static void labels() {
        System.out.println("\n== 2. Labels ==");
        check("none, a word, two words, dots dashes underscores, 40 characters",
                MysqlClients.validLabel("") && MysqlClients.validLabel("office") && MysqlClients.validLabel("Office 2")
                && MysqlClients.validLabel("a.b_c-d") && MysqlClients.validLabel("x".repeat(40)));
        check("a space at either end, two spaces, a dash first, an accent, 41 characters, null: refused",
                !MysqlClients.validLabel(" x") && !MysqlClients.validLabel("x ") && !MysqlClients.validLabel("a  b")
                && !MysqlClients.validLabel("-x") && !MysqlClients.validLabel("caffè") && !MysqlClients.validLabel("x".repeat(41))
                && !MysqlClients.validLabel(null));
    }

    static void list(Path base) throws Exception {
        System.out.println("\n== 3. The list and pf's file ==");
        MysqlClients.ensureAtBoot();
        check("no list yet: pf's file written all the same, empty but for its comment (pf.conf needs it)",
                Files.readString(MysqlClients.tableFile).equals(MysqlClients.tableText(List.of())) && MysqlClients.list().isEmpty());
        JSONObject a = MysqlClients.add("203.0.113.0/24", "office"), b = MysqlClients.add("2001:DB8::5", "");
        check("two added, the second in its canonical form", a.optBoolean("success") && b.optBoolean("success")
                && b.optString("address").equals("2001:db8::5") && MysqlClients.list().size() == 2);
        check("  pf's file: the comment, then one address per line",
                Files.readString(MysqlClients.tableFile).equals(MysqlClients.tableText(MysqlClients.list()))
                && Files.readString(MysqlClients.tableFile).endsWith("\n203.0.113.0/24\n2001:db8::5\n"));
        check("  the list 0600 (root's), pf's file 0644",
                PosixFilePermissions.toString(Files.getPosixFilePermissions(MysqlClients.state)).equals("rw-------")
                && PosixFilePermissions.toString(Files.getPosixFilePermissions(MysqlClients.tableFile)).equals("rw-r--r--"));
        check("the same address again, written otherwise: refused as already there",
                MysqlClients.add("2001:0db8::5", "").optString("errorKey").endsWith("twice"));
        check("a bad label or a bad address: refused, the list as it was", MysqlClients.add("198.51.100.7", "caffè").optString("errorKey").endsWith("label")
                && MysqlClients.add("198.51.100.7/16", "").optString("errorKey").endsWith("hostBits") && MysqlClients.list().size() == 2);
        check("removed by its canonical form, written otherwise", MysqlClients.remove("2001:db8:0::5").optBoolean("success")
                && MysqlClients.list().size() == 1 && !Files.readString(MysqlClients.tableFile).contains("2001:db8::5"));
        check("  an address not in the list: refused", MysqlClients.remove("198.51.100.7").optString("errorKey").endsWith("absent"));
        for (int i = MysqlClients.list().size(); i < MysqlClients.MAX; i++) MysqlClients.add("198.51.100." + i, "");
        check("at most " + MysqlClients.MAX + ": the next one refused", MysqlClients.list().size() == MysqlClients.MAX
                && MysqlClients.add("192.0.2.1", "").optString("errorKey").endsWith("many"));
        // A list edited by hand: what this class would not accept never reaches pf's table.
        Files.writeString(MysqlClients.state, "{\"clients\": [{\"address\": \"0.0.0.0/0\", \"label\": \"\"}, {\"address\": \"192.0.2.9\","
                + " \"label\": \"ok\"}, {\"address\": \"192.0.2.9\", \"label\": \"twice\"}, {\"address\": \"192.0.2.10\", \"label\": \"bad  label\"}]}");
        check("a list edited by hand: only what would be accepted, once", MysqlClients.list().size() == 1
                && MysqlClients.list().get(0).address().equals("192.0.2.9"));
        MysqlClients.ensureAtBoot();
        check("  and pf's file follows it at the start", Files.readString(MysqlClients.tableFile).endsWith("\n192.0.2.9\n")
                && !Files.readString(MysqlClients.tableFile).contains("0.0.0.0/0"));
        Files.writeString(MysqlClients.state, "not json");
        check("an unreadable list: nobody from outside", MysqlClients.list().isEmpty());
    }

    static void hosts() {
        System.out.println("\n== 4. SiteMysqlHost ==");
        check("a new user: this machine unless asked open", SiteMysqlHost.forNew(false).equals("localhost") && SiteMysqlHost.forNew(true).equals("%"));
        String own = "REQUIRE SUBJECT '/CN=user_ab12cd3/OU=account/O=Panel/C=IT' AND ISSUER '/CN=MySQL_CA/O=Panel/C=IT'";
        check("moved: RENAME USER, then what the account requires at its new host (MysqlAccounts' clause)",
                SiteMysqlHost.moveStatements("user_ab12cd3", "localhost", "%", own)
                        .equals(List.of("RENAME USER `user_ab12cd3`@'localhost' TO `user_ab12cd3`@'%'", "ALTER USER `user_ab12cd3`@'%' " + own)));
        check("  opened while the switch is off: REQUIRE SSL written, never left as it was",
                SiteMysqlHost.moveStatements("user_ab12cd3", "localhost", "%", "REQUIRE SSL")
                        .equals(List.of("RENAME USER `user_ab12cd3`@'localhost' TO `user_ab12cd3`@'%'", "ALTER USER `user_ab12cd3`@'%' REQUIRE SSL")));
        check("  back to this machine: its own certificate again",
                SiteMysqlHost.moveStatements("user_ab12cd3", "%", "localhost", own).get(1).equals("ALTER USER `user_ab12cd3`@'localhost' " + own));
    }
}
