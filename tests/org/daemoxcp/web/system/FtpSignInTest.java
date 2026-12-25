package org.daemoxcp.web.system;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.InetAddress;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Who may enter by FTP: the users as the panel keeps them (FtpUsers) and the small program pure-ftpd asks (FtpSignIn).
 * Everything in a temporary folder; the program is asked through its real socket.
 */
public class FtpSignInTest {

    static int failures = 0;

    static void check(boolean ok, String what) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failures++;
    }

    interface Doing { Object run() throws Exception; }

    static String refused(Doing d) {
        try {
            d.run();
            return "not refused";
        } catch (FtpUsers.Refused e) {
            return e.key;
        } catch (Exception e) {
            return e.toString();
        }
    }

    static FtpUsers.User user(String key, String name, String site, String folder, boolean on, String password, String... addresses) throws Exception {
        JSONArray a = new JSONArray();
        for (String s : addresses) a.put(new JSONObject().put("address", s).put("label", ""));
        return new FtpUsers.User(name, site, folder, FtpUsers.addresses(a), on, FtpUsers.hash(key, name, password), "2026-12-24T00:00:00Z", "2026-12-24T00:00:00Z");
    }

    static String ask(Path socket, String text) throws Exception {
        try (SocketChannel c = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            c.connect(UnixDomainSocketAddress.of(socket));
            c.write(ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8)));
            ByteBuffer b = ByteBuffer.allocate(4096);
            while (c.read(b) >= 0) { }
            return new String(b.array(), 0, b.position(), StandardCharsets.US_ASCII);
        }
    }

    static String question(String name, String password, String peer, boolean encrypted) {
        return "account:" + name + "\npassword:" + password + "\nlocalhost:198.51.100.1\nlocalport:21\npeer:" + peer + "\nsni_name:\nencrypted:"
                + (encrypted ? 1 : 0) + "\nend\n";
    }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory(Path.of("/var/tmp").toFile().isDirectory() ? Path.of("/var/tmp") : Path.of(System.getProperty("java.io.tmpdir")), "ftp");
        FtpUsers.state = dir.resolve("ftp-users.json");
        FtpUsers.tableFile = dir.resolve("ftp-clients.list");

        System.out.println("1. names, folders, passwords");
        for (String n : List.of("shop", "a-b_c9", "abc")) check(FtpUsers.validName(n), "a name: " + n);
        for (String n : List.of("ab", "9shop", "Shop", "shop.it", "shop ", "root:x", "a".repeat(33), "")) check(!FtpUsers.validName(n), "not a name: \"" + n + "\"");
        for (String f : List.of("", "shop", "shop/images", "a.b/c-d")) check(FtpUsers.validFolder(f), "a folder: \"" + f + "\"");
        for (String f : List.of("/", "/etc", "..", "a/../b", "a//b", "a/", ".git", "a b", "a\nb", "a/b/c/d/e/f/g/h/i")) check(!FtpUsers.validFolder(f), "not a folder: \"" + f.replace("\n", "\\n") + "\"");
        String p1 = FtpUsers.newPassword(), p2 = FtpUsers.newPassword();
        check(p1.length() == 24 && p1.chars().allMatch(c -> FtpUsers.ALPHABET.indexOf(c) >= 0) && !p1.equals(p2), "24 characters of the alphabet, never twice the same");
        check(FtpUsers.ALPHABET.chars().distinct().count() == FtpUsers.ALPHABET.length() && "0O1lI".chars().noneMatch(c -> FtpUsers.ALPHABET.indexOf(c) >= 0),
                "the alphabet has nothing twice and nothing that is taken for something else");

        System.out.println("2. addresses");
        check(FtpUsers.addresses(null).isEmpty(), "no list: from anywhere");
        check(FtpUsers.addresses(new JSONArray().put(new JSONObject().put("address", "2001:DB8:0:0::/64"))).get(0).address().equals("2001:db8::/64"), "an IPv6 network in its short form");
        check(refused(() -> FtpUsers.addresses(new JSONArray().put(new JSONObject().put("address", "home.example.net")))).equals("server.ftp.err.addressName"), "a name is refused: the server asks nothing of the DNS");
        check(refused(() -> FtpUsers.addresses(new JSONArray().put("198.51.100.7"))).equals("server.ftp.err.address"), "an entry that is not an object is refused");
        JSONObject one = new JSONObject().put("address", "198.51.100.7");
        check(refused(() -> FtpUsers.addresses(new JSONArray().put(one).put(one))).equals("mysqlConf.clients.err.twice"), "twice the same is refused");

        System.out.println("3. kept");
        FtpUsers.Saved empty = FtpUsers.read();
        check(empty.users().isEmpty() && empty.key().matches("[0-9a-f]{64}"), "the first time: nobody, and a new key");
        String key = empty.key();
        FtpUsers.User shop = user(key, "shop", "example.net", "", true, p1, "198.51.100.7", "2001:db8:1::/64");
        List<FtpUsers.User> all = FtpUsers.added(FtpUsers.added(empty.users(), shop), user(key, "images", "example.net", "shop/images", true, p2));
        all = FtpUsers.added(all, user(key, "stopped", "other.example.net", "", false, "right-one-of-the-stopped"));
        List<FtpUsers.User> three = all;
        check(refused(() -> FtpUsers.added(three, shop)).equals("server.ftp.err.taken"), "a name is one on the whole server");
        FtpUsers.save(empty.with(all));
        check(FtpUsers.read().users().equals(all) && FtpUsers.read().key().equals(key), "saved and read again, the same");
        check(java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(FtpUsers.state)).equals("rw-------"), "only its owner reads the file");
        check(!Files.readString(FtpUsers.state).contains(p1), "the password is not in it");
        check(!shop.json().has("hash") && !shop.json().toString().contains(shop.hash()), "the page is not given the hash");
        check(refused(() -> FtpUsers.changed(three, "other.example.net", "shop", u -> u.with(false))).equals("server.ftp.err.absent"), "a user is changed only from its own site");
        check(refused(() -> FtpUsers.without(three, "other.example.net", "shop")).equals("server.ftp.err.absent"), "a user is deleted only from its own site");
        check(FtpUsers.without(three, "example.net", "shop").size() == 2, "deleted from its own");
        Files.writeString(FtpUsers.state, "{\"key\": \"");
        String cut = refused(FtpUsers::read);
        check(cut.contains("cannot be read"), "a file cut halfway is an error, not \"nobody\"");
        FtpUsers.save(empty.with(all));
        JSONObject bad = new JSONObject(Files.readString(FtpUsers.state));
        bad.getJSONArray("users").getJSONObject(0).put("folder", "../other.example.net");
        bad.getJSONArray("users").getJSONObject(1).put("addresses", new JSONArray().put(new JSONObject().put("address", "anything")));
        Files.writeString(FtpUsers.state, bad.toString());
        List<FtpUsers.User> kept = FtpUsers.read().users();
        check(kept.size() == 2 && kept.get(0).name().equals("images") && !kept.get(0).on(), "edited by hand: a folder of another site is left out, a wrong address stops the user");

        System.out.println("4. pf's table");
        check(FtpUsers.tableText(List.of(shop)).endsWith("\n198.51.100.7\n2001:db8:1::/64\n"), "every user with its addresses: only those");
        check(FtpUsers.tableText(all).contains("\n0.0.0.0/0\n") && FtpUsers.tableText(all).contains("\n::/0\n"), "one without addresses: everybody reaches the port");
        check(FtpUsers.tableText(List.of(all.get(2))).lines().allMatch(l -> l.startsWith("#")), "nobody on: no address at all");

        System.out.println("5. the question");
        byte[] q = question("shop", p1, "198.51.100.7", true).getBytes(StandardCharsets.UTF_8);
        check(FtpSignIn.question(q).equals(new FtpSignIn.Question("shop", p1, "198.51.100.7", true)), "as pure-ftpd writes it");
        check(FtpSignIn.question("account:a\npassword:b\npeer:1.2.3.4\nencrypted:1\n".getBytes()) == null, "without its end: not a question");
        check(FtpSignIn.question(question("shop", "x\npeer:198.51.100.7", "203.0.113.9", true).getBytes()) == null, "a second \"peer:\" inside the password: not a question");
        check(FtpSignIn.question("account:a\npassword:b\npeer:1.2.3.4\nend\n".getBytes()) == null, "a field missing: not a question");

        System.out.println("6. the addresses of a user");
        JSONArray list = new JSONArray().put("198.51.100.0/24").put("2001:db8:1::/64").put("203.0.113.5");
        for (String a : List.of("198.51.100.200", "2001:db8:1::5", "2001:db8:1:0:ffff::1", "203.0.113.5", "::ffff:203.0.113.5")) check(FtpSignIn.allowed(list, FtpSignIn.address(a)), "in: " + a);
        for (String a : List.of("198.51.101.1", "2001:db8:1:1::5", "203.0.113.6", "::1")) check(!FtpSignIn.allowed(list, FtpSignIn.address(a)), "out: " + a);
        check(FtpSignIn.allowed(new JSONArray(), FtpSignIn.address("192.0.2.1")), "an empty list: from anywhere");
        check(!FtpSignIn.allowed(null, FtpSignIn.address("192.0.2.1")), "no list at all in the file: nobody");
        check(!FtpSignIn.allowed(new JSONArray().put("192.0.2.1").put("x"), FtpSignIn.address("192.0.2.1")), "an entry that is not an address: nobody, never everybody");
        check(!FtpSignIn.allowed(new JSONArray().put("192.0.2.0/99"), FtpSignIn.address("192.0.2.1")), "a network longer than an address: nobody");
        check(FtpSignIn.address("example.net") == null && FtpSignIn.address("fe80::1%vtnet0").equals(InetAddress.ofLiteral("fe80::1")), "never a name; an IPv6 zone is left out");

        System.out.println("7. the answers");
        Map<String, FtpUsers.Owner> owners = Map.of("example.net", new FtpUsers.Owner(1001, 1001), "other.example.net", new FtpUsers.Owner(1002, 1002));
        JSONObject file = FtpUsers.signInFile(empty.with(all), owners);
        check(file.getJSONArray("users").length() == 2, "the users that are stopped are not in the program's list");
        check(FtpUsers.signInFile(empty.with(all), Map.of()).getJSONArray("users").isEmpty(), "nor those of a site without its own user");
        check(FtpUsers.signInFile(empty.with(all), Map.of("example.net", new FtpUsers.Owner(80, 80))).getJSONArray("users").isEmpty(), "nor as a system user");
        FtpSignIn.Answer in = FtpSignIn.answer(file, FtpSignIn.question(q));
        check(in.in() && in.text().equals("auth_ok:1\nuid:1001\ngid:1001\ndir:/sites/example.net\nslow_tilde_expansion:1\nper_user_max:8\nend\n"), "the right one enters as the site's user");
        check(FtpSignIn.answer(file, new FtpSignIn.Question("images", p2, "203.0.113.77", true)).text().contains("\ndir:/sites/example.net/shop/images\n"), "one with a folder is closed in it, from anywhere");
        record Case(String what, FtpSignIn.Question q) {}
        for (Case c : List.of(new Case("a wrong password", new FtpSignIn.Question("shop", p2, "198.51.100.7", true)),
                new Case("another user's password", new FtpSignIn.Question("images", p1, "198.51.100.7", true)),
                new Case("an address that is not in the list", new FtpSignIn.Question("shop", p1, "198.51.100.8", true)),
                new Case("a name that is not there", new FtpSignIn.Question("nobody", p1, "198.51.100.7", true)),
                new Case("a stopped user", new FtpSignIn.Question("stopped", "right-one-of-the-stopped", "198.51.100.7", true)),
                new Case("the system's root", new FtpSignIn.Question("root", "", "198.51.100.7", true)),
                new Case("not encrypted", new FtpSignIn.Question("shop", p1, "198.51.100.7", false)),
                new Case("an address that cannot be read", new FtpSignIn.Question("shop", p1, "?", true)))) {
            FtpSignIn.Answer a = FtpSignIn.answer(file, c.q());
            check(!a.in() && a.text().equals(FtpSignIn.NO), c.what() + ": the same \"no\"");
            check(!a.log().contains(p1) && !a.log().contains("nobody") && !a.log().contains("root"), "  and the log has neither the password nor what was typed for a name (" + a.log() + ")");
        }
        check(!FtpSignIn.answer(null, FtpSignIn.question(q)).in(), "a list that cannot be read: nobody");
        check(!FtpSignIn.answer(new JSONObject(file.toString()).put("key", ""), FtpSignIn.question(q)).in(), "a list without its key: nobody");
        JSONObject away = new JSONObject(file.toString());
        away.getJSONArray("users").getJSONObject(0).put("dir", "/etc");
        check(!FtpSignIn.answer(away, FtpSignIn.question(q)).in(), "a folder that is not a site's: nobody");
        for (String d : List.of("one.example.net/../two.example.net", "..", "one.example.net/..")) {
            away.getJSONArray("users").getJSONObject(0).put("dir", FtpJail.SITES + "/" + d);
            check(!FtpSignIn.answer(away, FtpSignIn.question(q)).in(), "  nor one that goes up from it: " + d);
        }
        away.getJSONArray("users").getJSONObject(0).put("dir", FtpJail.SITES + "/one.example.net/v1..2");
        check(FtpUsers.validFolder("v1..2") && FtpSignIn.answer(away, FtpSignIn.question(q)).in(), "  two dots inside a name are only a name, for the page and here");

        System.out.println("8. who tries passwords");
        FtpSignIn.Refusals r = new FtpSignIn.Refusals();
        InetAddress a = InetAddress.ofLiteral("2001:db8:9::1"), near = InetAddress.ofLiteral("2001:db8:9:0:1::2"), far = InetAddress.ofLiteral("2001:db8:9:1::1");
        for (int i = 0; i < FtpSignIn.MAX_REFUSED; i++) { check(i > 0 || !r.tooMany(a, 0), "the first is looked at"); r.refused(a, 0); }
        check(r.tooMany(a, 1) && r.tooMany(near, 1) && !r.tooMany(far, 1), "after ten, its whole /64 is not looked at; another one is");
        check(!r.tooMany(a, java.util.concurrent.TimeUnit.MINUTES.toNanos(FtpSignIn.WINDOW_MINUTES)), "a quarter of an hour later it is looked at again");
        r.entered(near);
        check(!r.tooMany(a, 1), "who enters is counted from the beginning");

        System.out.println("9. the program, through its socket");
        Path users = dir.resolve("sign-in.json"), socket = dir.resolve("s"), log = dir.resolve("sign-in.log");
        Files.writeString(users, file.toString());
        Files.createFile(log);
        Thread t = Thread.ofPlatform().daemon().start(() -> {
            try {
                FtpSignIn.serve(users, socket, log);
            } catch (Exception e) {
                System.out.println("  FAILED the program ended: " + e);
            }
        });
        for (int i = 0; i < 100 && !Files.readString(log).contains("started"); i++) Thread.sleep(50);
        check(java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(socket)).equals("rw-------"), "only its own user (and root) can ask");
        check(ask(socket, question("shop", p1, "198.51.100.7", true)).startsWith("auth_ok:1\nuid:1001\n"), "the right one enters");
        check(ask(socket, question("shop", p1, "198.51.100.8", true)).equals(FtpSignIn.NO), "from another address it does not");
        Files.writeString(users, FtpUsers.signInFile(empty.with(FtpUsers.changed(all, "example.net", "shop", u -> u.with(false))), owners).toString());
        check(ask(socket, question("shop", p1, "198.51.100.7", true)).equals(FtpSignIn.NO), "stopped a moment ago: it does not enter any more");
        Files.writeString(users, "{");
        check(ask(socket, question("images", p2, "198.51.100.7", true)).equals(FtpSignIn.NO), "the list cut halfway: nobody");
        Files.writeString(users, file.toString());
        try {
            check(ask(socket, "x".repeat(20_000)).equals(FtpSignIn.NO), "a question without end: no");
        } catch (java.io.IOException e) {
            check(true, "a question without end: closed on it (" + e.getMessage() + ")");
        }
        check(ask(socket, question("images", p2, "198.51.100.7", true)).startsWith("auth_ok:1\n"), "  and the next one is answered");
        for (int i = 0; i < FtpSignIn.MAX_REFUSED; i++) ask(socket, question("shop", "no", "192.0.2.50", true));
        check(ask(socket, question("images", p2, "192.0.2.50", true)).equals(FtpSignIn.NO), "after ten wrong ones, not even the right one, from there");
        check(ask(socket, question("images", p2, "192.0.2.51", true)).startsWith("auth_ok:1\n"), "from elsewhere it does");
        try (SocketChannel silent = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            silent.connect(UnixDomainSocketAddress.of(socket));
            long from = System.nanoTime();
            silent.read(ByteBuffer.allocate(10));
            long s = (System.nanoTime() - from) / 1_000_000_000;
            check(s >= FtpSignIn.SECONDS - 1 && s <= FtpSignIn.SECONDS + 3, "who asks nothing is closed after its time (" + s + " s)");
        }
        String said = Files.readString(log);
        check(said.contains(" entered: shop from 198.51.100.7\n") && said.contains(" refused: shop, right password, address not in its list from 198.51.100.8\n")
                && said.contains(" refused: shop, wrong password from 192.0.2.50\n"), "the log says who, and why not");
        check(!said.contains(p1) && !said.contains(p2), "and never a password");
        check(t.isAlive(), "the program still runs");

        try (var s = Files.walk(dir)) {
            for (Path x : s.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(x);
        }
        System.out.println(failures == 0 ? "ALL OK" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}
