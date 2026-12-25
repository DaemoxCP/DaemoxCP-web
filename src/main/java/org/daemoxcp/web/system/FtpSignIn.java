package org.daemoxcp.web.system;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.net.InetAddress;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Who may enter by FTP: a small program of its own, with a user of its own (daemoxcp_ftp) that can read the users' list
 * and nothing else. pure-ftpd asks it at every sign-in through a local socket (its "ExtAuth"), and lets in only who it says.
 *
 * <p>Why a program: a user's own addresses, IPv4 and IPv6, have to be looked at before the password counts, and pure-ftpd's
 * own list of users cannot hold an IPv6 address (its fields are separated by colons; read in its source, 1.0.55). Why
 * not the panel: whoever can write to the FTP port has bytes read here before any password, and nothing of the panel's
 * should be on that road; and the panel may be stopped while the sites' FTP goes on.
 *
 * <p>With this program stopped, or its list unreadable, nobody enters: pure-ftpd takes no answer for "no".
 *
 * <p>The question (pure-ftpd, log_extauth.c): {@code account:}, {@code password:}, {@code localhost:}, {@code localport:}, {@code peer:},
 * {@code sni_name:}, {@code encrypted:}, one a line, then {@code end}. A name, a password or an address that is not right gets the
 * same answer after the same work: the three are always looked at, with a hash that nobody's password has when the name
 * is not there.
 */
public final class FtpSignIn {

    private FtpSignIn() {}

    /** The system user it runs as. */
    static final String USER = "daemoxcp_ftp";
    static final String GECOS = Product.NAME + " FTP sign-in";

    /** At most this much in a question, this long for one, this many at the same time. */
    static final int MAX_QUESTION = 8192, SECONDS = 5, AT_ONCE = 64;
    /** After this many refusals from an address (an IPv6 one with its whole /64) in this time, refused without looking. */
    static final int MAX_REFUSED = 10, WINDOW_MINUTES = 15;
    /** The addresses remembered at most: past it the oldest is forgotten, never the memory filled. */
    static final int MAX_REMEMBERED = 10_000;

    static final String NO = "auth_ok:-1\nend\n";

    /** What pure-ftpd asks. */
    record Question(String account, String password, String peer, boolean encrypted) {}

    /** The answer, and what the log says of it: never the password, and a name only when it is a user's. */
    record Answer(String text, boolean in, String log) {}

    // ---------- the question ----------

    /** The question in those bytes; null when it is not one that pure-ftpd writes. Pure. */
    static Question question(byte[] bytes) {
        String text = new String(bytes, StandardCharsets.ISO_8859_1);
        if (!text.endsWith("\nend\n")) return null;
        Map<String, String> f = new HashMap<>();
        for (String line : text.substring(0, text.length() - "\nend\n".length()).split("\n", -1)) {
            int colon = line.indexOf(':');
            // Each once: a second "peer:" would be somebody else's word for where a client comes from.
            if (colon < 1 || f.put(line.substring(0, colon), line.substring(colon + 1)) != null) return null;
        }
        String account = f.get("account"), password = f.get("password"), peer = f.get("peer"), encrypted = f.get("encrypted");
        if (account == null || password == null || peer == null || encrypted == null) return null;
        // The bytes a client sent are UTF-8 or nothing we made: names and passwords of ours are plain ASCII.
        return new Question(account, password, peer, encrypted.equals("1"));
    }

    // ---------- the answer ----------

    /** The answer to a question, from the users' file. Pure. */
    static Answer answer(JSONObject file, Question q) {
        if (q == null) return new Answer(NO, false, "a question that is not one");
        InetAddress from = address(q.peer());
        String key = file == null ? "" : file.optString("key", "");
        if (!FtpUsers.validHash(key)) return new Answer(NO, false, "refused: the users' list cannot be read");
        JSONObject user = null;
        JSONArray all = file.optJSONArray("users");
        for (int i = 0; all != null && i < all.length(); i++) {
            JSONObject o = all.optJSONObject(i);
            if (o != null && q.account().equals(o.optString("name", ""))) user = o;
        }
        boolean known = user != null && FtpUsers.validName(q.account());
        // The same work whether the user is there or not.
        String kept = known ? user.optString("hash", "") : "0".repeat(64);
        String name = known ? q.account() : "x".repeat(8);
        boolean right = MessageDigest.isEqual(FtpUsers.hash(key, name, q.password()).getBytes(StandardCharsets.US_ASCII),
                kept.getBytes(StandardCharsets.US_ASCII));
        boolean here = allowed(known ? user.optJSONArray("from") : new JSONArray().put("0.0.0.0"), from);
        String what = known ? q.account() : "a name that is not there";
        if (from == null) return new Answer(NO, false, "refused: " + what + ", from an address that cannot be read");
        if (!known) return new Answer(NO, false, "refused: " + what);
        if (!right) return new Answer(NO, false, "refused: " + what + ", wrong password");
        if (!here) return new Answer(NO, false, "refused: " + what + ", right password, address not in its list");
        if (!q.encrypted()) return new Answer(NO, false, "refused: " + what + ", not encrypted");
        int uid = user.optInt("uid", 0), gid = user.optInt("gid", 0);
        String dir = user.optString("dir", "");
        if (uid < 1000 || gid < 1000 || !dir.startsWith(FtpJail.SITES + "/") || (dir + "/").contains("/../") || !dir.matches("/[A-Za-z0-9/._-]+"))
            return new Answer(NO, false, "refused: " + what + ", its entry in the list is not right");
        return new Answer("auth_ok:1\nuid:" + uid + "\ngid:" + gid + "\ndir:" + dir + "\nslow_tilde_expansion:1\nper_user_max:"
                + FtpUsers.MAX_SESSIONS + "\nend\n", true, "entered: " + what);
    }

    /** An address as a number, never a name asked to the DNS; null when it is not one. An IPv6 zone (%vtnet0) is left out. Pure. */
    static InetAddress address(String text) {
        if (text == null) return null;
        int zone = text.indexOf('%');
        String t = zone > 0 ? text.substring(0, zone) : text;
        if (t.length() > 45 || !t.matches("[0-9A-Fa-f:.]+")) return null;
        try {
            return InetAddress.ofLiteral(t);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * Whether that address is in a user's list: every address when the list is there and empty; none when it is missing
     * or one of its entries is not an address (a file cut or edited by hand never opens to everybody). Pure.
     */
    static boolean allowed(JSONArray list, InetAddress from) {
        if (list == null || from == null) return false;
        boolean in = list.isEmpty();
        for (int i = 0; i < list.length(); i++) {
            String[] p = list.optString(i, "").split("/", -1);
            InetAddress net = p.length > 2 ? null : address(p[0]);
            if (net == null || p.length == 2 && !p[1].matches("[0-9]{1,3}")) return false;
            byte[] a = net.getAddress(), b = from.getAddress();
            int prefix = p.length == 2 ? Integer.parseInt(p[1]) : a.length * 8;
            if (prefix > a.length * 8) return false;
            if (a.length == b.length && samePrefix(a, b, prefix)) in = true;
        }
        return in;
    }

    private static boolean samePrefix(byte[] a, byte[] b, int prefix) {
        for (int bit = 0; bit < prefix; bit++) {
            int mask = 0x80 >>> (bit % 8);
            if ((a[bit / 8] & mask) != (b[bit / 8] & mask)) return false;
        }
        return true;
    }

    // ---------- who tries passwords ----------

    /** The refusals of each address, the oldest forgotten first. */
    static final class Refusals {
        private record Count(int n, long since) {}

        private final Map<String, Count> counts = new LinkedHashMap<>() {
            @Override protected boolean removeEldestEntry(Map.Entry<String, Count> e) { return size() > MAX_REMEMBERED; }
        };

        /** An IPv4 address, or the /64 of an IPv6 one: whoever has one address of a /64 has them all. Pure. */
        static String who(InetAddress a) {
            if (a == null) return "?";
            byte[] b = a.getAddress();
            return b.length == 4 ? a.getHostAddress() : java.util.HexFormat.of().formatHex(b, 0, 8);
        }

        synchronized boolean tooMany(InetAddress a, long nanos) {
            Count c = counts.get(who(a));
            return c != null && nanos - c.since() < TimeUnit.MINUTES.toNanos(WINDOW_MINUTES) && c.n() >= MAX_REFUSED;
        }

        synchronized void refused(InetAddress a, long nanos) {
            Count c = counts.get(who(a));
            boolean old = c == null || nanos - c.since() >= TimeUnit.MINUTES.toNanos(WINDOW_MINUTES);
            counts.put(who(a), new Count(old ? 1 : c.n() + 1, old ? nanos : c.since()));
        }

        synchronized void entered(InetAddress a) { counts.remove(who(a)); }
    }

    // ---------- the program ----------

    /** The users' list, the socket, the log: in this order. */
    public static void main(String[] args) throws Exception {
        if (args.length != 3) {
            System.err.println("usage: FtpSignIn <users' list> <socket> <log>");
            System.exit(64);
        }
        serve(Path.of(args[0]), Path.of(args[1]), Path.of(args[2]));
    }

    /** Answers until the process ends. Each question has its own thread and its own time. */
    static void serve(Path list, Path socket, Path log) throws IOException {
        Files.deleteIfExists(socket);
        Refusals refusals = new Refusals();
        Semaphore places = new Semaphore(AT_ONCE);
        ScheduledExecutorService clock = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().factory());
        try (ServerSocketChannel server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            server.bind(UnixDomainSocketAddress.of(socket));
            Files.setPosixFilePermissions(socket, PosixFilePermissions.fromString("rw-------"));
            write(log, "started");
            while (true) {
                SocketChannel c = server.accept();
                places.acquireUninterruptibly();
                Thread.ofVirtual().start(() -> {
                    // A question that does not come, or an answer nobody reads, ends with its time.
                    var end = clock.schedule(() -> close(c), SECONDS, TimeUnit.SECONDS);
                    try (c) {
                        one(c, list, log, refusals);
                    } catch (IOException | RuntimeException e) {
                        // closed at the other end, or by the clock: pure-ftpd takes it for a "no"
                    } finally {
                        end.cancel(false);
                        places.release();
                    }
                });
            }
        }
    }

    private static void one(SocketChannel c, Path list, Path log, Refusals refusals) throws IOException {
        Question q = question(read(c));
        InetAddress from = q == null ? null : address(q.peer());
        boolean many = refusals.tooMany(from, System.nanoTime());
        Answer a = answer(file(list), q);
        if (many) a = new Answer(NO, false, "refused: too many wrong ones from there, not looked at for " + WINDOW_MINUTES + " minutes");
        else if (a.in()) refusals.entered(from);
        else refusals.refused(from, System.nanoTime());
        write(log, a.log() + " from " + (from == null ? "?" : from.getHostAddress()));
        ByteBuffer out = ByteBuffer.wrap(a.text().getBytes(StandardCharsets.US_ASCII));
        while (out.hasRemaining()) c.write(out);
    }

    /** What comes until "end", at most MAX_QUESTION bytes. */
    private static byte[] read(SocketChannel c) throws IOException {
        ByteBuffer b = ByteBuffer.allocate(MAX_QUESTION);
        byte[] end = "\nend\n".getBytes(StandardCharsets.US_ASCII);
        while (b.hasRemaining() && c.read(b) >= 0) {
            int n = b.position();
            if (n >= end.length && java.util.Arrays.equals(b.array(), n - end.length, n, end, 0, end.length)) break;
        }
        return java.util.Arrays.copyOf(b.array(), b.position());
    }

    /** The list as it is now, read at every question: a user stopped a moment ago does not enter. Null when it cannot be read. */
    private static JSONObject file(Path list) {
        try {
            return new JSONObject(Files.readString(list));
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** One line, the moment in UTC first. The log that cannot be written never keeps anybody out or lets anybody in. */
    private static synchronized void write(Path log, String line) {
        try {
            Files.writeString(log, Instant.now().truncatedTo(ChronoUnit.SECONDS) + " " + line + "\n",
                    StandardOpenOption.APPEND, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException e) {
            // nowhere to say it: nobody reads this program's output (daemon -f)
        }
    }

    private static void close(SocketChannel c) {
        try {
            c.close();
        } catch (IOException e) {
            // closed already
        }
    }
}
