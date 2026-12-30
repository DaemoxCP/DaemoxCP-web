package org.daemoxcp.web.system;

import org.daemoxcp.web.security.InputProfiles;
import org.json.JSONArray;
import org.json.JSONObject;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * The sites' FTP users, as the panel keeps them: a name, the site, the folder of the site it is closed in, the addresses it
 * may come from, whether it is on, and its password's hash. What the program that lets people in reads
 * ({@link FtpSignIn}) and pf's table are drawn from here and from nowhere else.
 *
 * <p>An FTP user is never a user of the server: it signs in as the site's own user, so the operating system keeps one
 * site from another, and it has no shell and no other service. The password is the panel's (24 characters from a CSPRNG,
 * about 140 bits), said once when it is made and kept as a keyed hash only: nobody can guess that many, so the hash need not
 * be a slow one, and a fast one gives who tries passwords nothing to keep the server busy with.
 *
 * <p>The addresses are optional: with none written the user may come from anywhere. When every user that is on has its own,
 * pf opens the FTP ports to those addresses alone, and nobody else gets an answer.
 */
public final class FtpUsers {

    private static final Logger LOGGER = Logger.getLogger(FtpUsers.class.getName());

    private FtpUsers() {}

    /** pf's table of the addresses the FTP ports answer to, and its file. */
    public static final String PF_TABLE = "ftp_clients";
    static Path state = Path.of(RcService.DATA_DIR, "ftp-users.json");
    public static Path tableFile = Path.of(RcService.DATA_DIR, "ftp-clients.list");

    /** At most this many users on the server, and this many addresses for each. */
    public static final int MAX = 200, MAX_ADDRESSES = 50;

    /** HMAC-SHA256 in hexadecimal: the password's hash, and the shape of its key. */
    private static final Pattern HEX_256 = Pattern.compile("[0-9a-f]{64}");

    /** Letters and digits that are not taken for one another when read aloud or copied by hand (no 0 O 1 l I). */
    static final String ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789";
    static final int PASSWORD_LENGTH = 24;

    /** One user. {@code folder}: below public_html, "" for all of it. The two moments in UTC (ISO 8601). */
    public record User(String name, String site, String folder, List<MysqlClients.Entry> addresses, boolean on, String hash,
                       String created, String passwordAt) {
        public User {
            addresses = List.copyOf(addresses);
        }

        /** What the page shows: everything but the hash. */
        public JSONObject json() {
            JSONArray a = new JSONArray();
            for (MysqlClients.Entry e : addresses) a.put(new JSONObject().put("address", e.address()).put("label", e.label()));
            return new JSONObject().put("name", name).put("site", site).put("folder", folder).put("addresses", a).put("on", on)
                    .put("created", created).put("passwordAt", passwordAt);
        }

        User with(boolean on) { return new User(name, site, folder, addresses, on, hash, created, passwordAt); }
        User with(List<MysqlClients.Entry> addresses) { return new User(name, site, folder, addresses, on, hash, created, passwordAt); }
        User withFolder(String folder) { return new User(name, site, folder, addresses, on, hash, created, passwordAt); }
        User withPassword(String hash) { return new User(name, site, folder, addresses, on, hash, created, now()); }
    }

    /** What cannot be done, as the key of the page's text and what it says it about. */
    public static final class Refused extends Exception {
        public final String key, hint;

        Refused(String key, String hint) {
            super(key + (hint.isEmpty() ? "" : " (" + hint + ")"));
            this.key = key;
            this.hint = hint;
        }
    }

    // ---------- what may be written ----------

    public static boolean validName(String name) {
        return InputProfiles.FTP_NAME.fits(name);
    }

    /** A folder below public_html as written on the page ("shop/images"), "" for public_html itself; never "..", never a hidden one. Pure. */
    public static boolean validFolder(String folder) {
        return folder != null && (folder.isEmpty() || InputProfiles.FTP_FOLDER.fits(folder));
    }

    static boolean validHash(String hash) {
        return hash != null && HEX_256.matcher(hash).matches();
    }

    /** The password's hash, tied to the name: the same password of two users gives two hashes. Pure. */
    static String hash(String key, String name, String password) {
        if (!validHash(key)) throw new IllegalArgumentException("not the key of the FTP passwords");
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(HexFormat.of().parseHex(key), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal((name + ":" + password).getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA256 is not there", e);
        }
    }

    private static String newKey() {
        byte[] b = new byte[32];
        new SecureRandom().nextBytes(b);
        return HexFormat.of().formatHex(b);
    }

    /** A new password: every character drawn evenly from the alphabet. */
    static String newPassword() {
        SecureRandom r = new SecureRandom();
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < PASSWORD_LENGTH; i++) b.append(ALPHABET.charAt(r.nextInt(ALPHABET.length())));
        return b.toString();
    }

    /**
     * The addresses as the page sends them ([{"address", "label"}]), each in its canonical form: an address or a network,
     * never a name (the FTP server is closed in a jail that asks nothing of the DNS), none twice. Pure.
     */
    static List<MysqlClients.Entry> addresses(JSONArray a) throws Refused {
        List<MysqlClients.Entry> out = new ArrayList<>();
        if (a == null) return out;
        if (a.length() > MAX_ADDRESSES) throw new Refused("server.ftp.err.manyAddresses", String.valueOf(MAX_ADDRESSES));
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o == null) throw new Refused("server.ftp.err.address", "");
            String text = o.optString("address", ""), label = o.optString("label", "");
            if (MysqlClients.isName(text)) throw new Refused("server.ftp.err.addressName", text);
            MysqlClients.Parsed p = MysqlClients.parse(text);
            if (!p.ok()) throw new Refused(p.error(), p.hint());
            if (!MysqlClients.validLabel(label)) throw new Refused("mysqlConf.clients.err.label", "");
            if (out.stream().anyMatch(e -> e.address().equals(p.address()))) throw new Refused("mysqlConf.clients.err.twice", p.address());
            out.add(new MysqlClients.Entry(p.address(), label));
        }
        return out;
    }

    // ---------- kept ----------

    /**
     * The users as saved. What this class would not accept is left out, so that a file edited by hand cannot put a
     * colon or a folder of another site in the FTP server's file. One that cannot be read is an IOException every time,
     * and stays where it is until a person says to start again ({@link #setAside}): put aside by the first look, as the
     * panel's other state files are, the second one would find no file, and every user would be gone without a word.
     */
    static Saved read() throws IOException {
        List<User> out = new ArrayList<>();
        if (!Files.exists(state, LinkOption.NOFOLLOW_LINKS)) return new Saved(newKey(), out);
        if (!Files.isRegularFile(state, LinkOption.NOFOLLOW_LINKS)) throw new IOException("the FTP users' list is not a file: " + state);
        JSONObject read;
        try {
            org.json.JSONTokener t = new org.json.JSONTokener(Files.readString(state));
            read = t.nextValue() instanceof JSONObject o && t.nextClean() == 0 ? o : null;
        } catch (org.json.JSONException e) {
            read = null;
        }
        if (read == null || !validHash(read.optString("key", "")) || read.optJSONArray("users") == null)
            throw new IOException("the FTP users' list cannot be read: " + state);
        String key = read.getString("key");
        JSONArray a = read.getJSONArray("users");
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            User u = o == null ? null : user(o);
            if (u == null || out.stream().anyMatch(x -> x.name().equals(u.name()))) {
                LOGGER.info("[FtpUsers] entry " + (i + 1) + " of " + state + " is not one the panel writes: left out");
                continue;
            }
            out.add(u);
        }
        return new Saved(key, out);
    }

    private static User user(JSONObject o) {
        String name = o.optString("name", ""), site = o.optString("site", ""), folder = o.optString("folder", ""), hash = o.optString("hash", "");
        if (!validName(name) || !org.daemoxcp.web.webserver.SecurityUtils.isValidDomain(site) || !validFolder(folder) || !validHash(hash)) return null;
        try {
            // An address that is not one: the user stays, off, never open to everybody.
            return new User(name, site, folder, addresses(o.optJSONArray("addresses")), o.opt("on") instanceof Boolean b && b, hash,
                    o.optString("created", ""), o.optString("passwordAt", ""));
        } catch (Refused e) {
            return new User(name, site, folder, List.of(), false, hash, o.optString("created", ""), o.optString("passwordAt", ""));
        }
    }

    /** The users and the key of their passwords' hashes, one for the server, made the first time. */
    record Saved(String key, List<User> users) {
        Saved {
            users = List.copyOf(users);
        }

        Saved with(List<User> users) { return new Saved(key, users); }
    }

    /** A list that cannot be read, renamed beside where it was: where it went, or null when it can be read or did not move. */
    static java.nio.file.Path setAside() {
        try {
            read();
            return null;
        } catch (IOException e) {
            return StateFiles.setAside(state, "asked by an administrator");
        }
    }

    /** The users saved, only root reading them, and pf's file of their addresses. Never at the same time as {@link #tableAtBoot}. */
    static synchronized void save(Saved saved) throws IOException {
        JSONArray a = new JSONArray();
        for (User u : saved.users()) a.put(u.json().put("hash", u.hash()));
        StateFiles.write(state, new JSONObject().put("key", saved.key()).put("users", a), "rw-------");
        AtomicReplace.text(tableFile, tableText(saved.users()), "rw-r--r--");
    }

    /** The users of a site, by name. */
    static List<User> of(List<User> users, String site) {
        return users.stream().filter(u -> u.site().equals(site)).sorted(java.util.Comparator.comparing(User::name)).toList();
    }

    /** One more. The name is one on the whole server: the FTP server knows its users by the name alone. Pure. */
    static List<User> added(List<User> users, User u) throws Refused {
        if (!validName(u.name())) throw new Refused("server.ftp.err.name", "");
        if (!validFolder(u.folder())) throw new Refused("server.ftp.err.folder", "");
        if (users.stream().anyMatch(x -> x.name().equals(u.name()))) throw new Refused("server.ftp.err.taken", u.name());
        if (users.size() >= MAX) throw new Refused("server.ftp.err.many", String.valueOf(MAX));
        List<User> out = new ArrayList<>(users);
        out.add(u);
        return out;
    }

    /** The user of that site changed; refused when it is not there or is another site's. Pure. */
    static List<User> changed(List<User> users, String site, String name, UnaryOperator<User> change) throws Refused {
        List<User> out = new ArrayList<>(users);
        for (int i = 0; i < out.size(); i++)
            if (out.get(i).name().equals(name) && out.get(i).site().equals(site)) {
                out.set(i, change.apply(out.get(i)));
                return out;
            }
        throw new Refused("server.ftp.err.absent", name);
    }

    /** Without that user of that site; refused when it is not there. Pure. */
    static List<User> without(List<User> users, String site, String name) throws Refused {
        List<User> out = new ArrayList<>(users);
        if (!out.removeIf(u -> u.name().equals(name) && u.site().equals(site))) throw new Refused("server.ftp.err.absent", name);
        return out;
    }

    // ---------- what the FTP server and pf read ----------

    /** Whether somebody may come from anywhere: a user that is on and has no addresses. Pure. */
    static boolean openToEveryone(List<User> users) {
        return users.stream().anyMatch(u -> u.on() && u.addresses().isEmpty());
    }

    /**
     * pf's file: the addresses of the users that are on, each once; every address when one of them has none written.
     * Nobody on: no address at all, and nobody reaches the ports. Pure.
     */
    static String tableText(List<User> users) {
        StringBuilder b = new StringBuilder("# The addresses the FTP ports answer to, written by " + Product.NAME
                + " from the sites' FTP users. Edit them there.\n");
        LinkedHashSet<String> lines = new LinkedHashSet<>();
        if (openToEveryone(users)) {
            b.append("# Everyone: a user has no addresses of its own.\n");
            lines.addAll(MysqlClients.EVERY_ADDRESS);
        } else {
            for (User u : users) if (u.on()) for (MysqlClients.Entry e : u.addresses()) lines.add(e.address());
        }
        for (String line : lines) b.append(line).append('\n');
        return b.toString();
    }

    /**
     * pf's file as the users say, before pf reads its rules. Users that cannot be read: the file of before stays, and
     * without one nobody reaches the ports. Never an error of its own.
     */
    public static synchronized void tableAtBoot() {
        try {
            String want;
            try {
                want = tableText(read().users());
            } catch (IOException e) {
                LOGGER.warning("[FtpUsers] " + e.getMessage());
                if (Files.isRegularFile(tableFile, LinkOption.NOFOLLOW_LINKS)) return;
                want = tableText(List.of());
            }
            if (!Files.isRegularFile(tableFile, LinkOption.NOFOLLOW_LINKS) || !Files.readString(tableFile).equals(want)) AtomicReplace.text(tableFile, want, "rw-r--r--");
        } catch (IOException e) {
            LOGGER.log(org.daemoxcp.web.util.LinkTarget.level(e), "[FtpUsers] pf's file not written: " + e.getMessage());
        }
    }

    /** The user a site's files belong to, by number: what its FTP users become once in. */
    record Owner(int uid, int gid) {}

    /**
     * What {@link FtpSignIn} reads: only the users that are on and whose site has its own user, each with what the FTP
     * server is told (the numbers to become, the folder in the jail it is closed in) and the addresses it may come from.
     * A user of a site without its own user is left out: it would enter as somebody it is not. Pure.
     */
    static JSONObject signInFile(Saved saved, Map<String, Owner> owners) {
        JSONArray a = new JSONArray();
        for (User u : saved.users()) {
            Owner o = owners.get(u.site());
            if (!u.on() || o == null || o.uid() < 1000 || o.gid() < 1000) continue;
            JSONArray from = new JSONArray();
            for (MysqlClients.Entry e : u.addresses()) from.put(e.address());
            a.put(new JSONObject().put("name", u.name()).put("hash", u.hash()).put("uid", o.uid()).put("gid", o.gid())
                    .put("dir", FtpJail.SITES + "/" + u.site() + (u.folder().isEmpty() ? "" : "/" + u.folder())).put("from", from));
        }
        return new JSONObject().put("key", saved.key()).put("users", a);
    }

    /** Connections at the same time for one user. */
    static final int MAX_SESSIONS = 8;

    private static String now() {
        return Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();
    }
}
