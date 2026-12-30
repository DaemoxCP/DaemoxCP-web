package org.daemoxcp.web.system;

import org.daemoxcp.web.util.HostLiteral;
import org.daemoxcp.web.util.Shell;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * The addresses MySQL accepts from outside this machine: the administrator's list, in pf's table {@code <mysql_clients>}
 * (29/11/2026, security review, M6, the owner's decision).
 *
 * <p>Until then the MySQL page's "Remote connections" switch opened MySQL's port in pf to every address of the internet,
 * and every site's MySQL user ({@code user@'%'}) could be tried from anywhere. MySQL's own guidelines
 * (security-guidelines): "Never grant privileges to all hosts", and the port "should not be accessible from untrusted
 * hosts". Now the switch still decides whether MySQL listens beyond this machine, and pf lets in only the addresses and
 * networks of this list: with the switch on and the list empty, nobody from outside.
 *
 * <p>Each entry is an IPv4 or IPv6 address, or a network with its prefix (IPv4 /8 to /32, IPv6 /16 to /128: a wider
 * one is half the internet), written as such: a network with bits after its prefix is refused with the network's
 * own address, never changed into it (r4). A label of its own (letters, digits, space, . _ -) says whose it is.
 * Kept in {@code mysql-clients.json} (address and label) and written for pf in {@code mysql-clients.list}, one address
 * per line, which pf.conf loads with {@code persist file}; a change replaces the table in pf at once, the rest of pf
 * untouched.
 *
 * <p>19/12/2026, the owner: who reaches MySQL from outside is the administrator's choice, "everyone" or a list of
 * addresses or names, with or without the client certificate. So:
 * <ul>
 *   <li>an entry may also be a host name (lowercase, as written: r4 refuses, never changes it). The panel resolves it
 *       when it is added (a name with no address now is refused) and again every {@link #EVERY}, and pf's table holds
 *       its IPv4 and IPv6 addresses (at most {@link #MAX_PER_NAME}). A name that stops resolving keeps the addresses
 *       it had for about {@link #KEPT} (a DNS that does not answer for a while does not shut its owner out), then they
 *       go. Whoever controls the name's DNS chooses who gets in: a name only the administrator controls;</li>
 *   <li>"everyone": pf's table holds every IPv4 and IPv6 address ({@link #EVERY_ADDRESS}), the list stays saved for
 *       when it is chosen again. pf.conf does not change: only the table does. Encryption and the client certificate
 *       are chosen on the MySQL TLS page (MysqlTlsActions), and the MySQL page says which apply.</li>
 * </ul>
 */
public final class MysqlClients {

    private static final Logger LOGGER = Logger.getLogger(MysqlClients.class.getName());

    private MysqlClients() {}

    /** pf's table, and the files: the list with its labels, and pf's copy. */
    public static final String PF_TABLE = "mysql_clients";
    static Path state = Path.of(RcService.DATA_DIR, "mysql-clients.json");
    public static Path tableFile = Path.of(RcService.DATA_DIR, "mysql-clients.list");

    /** At most this many entries. */
    public static final int MAX = 100;
    static final int MIN_PREFIX_V4 = 8, MIN_PREFIX_V6 = 16;
    private static final Pattern IPV4 = Pattern.compile("(25[0-5]|2[0-4][0-9]|1[0-9][0-9]|[1-9]?[0-9])(\\.(25[0-5]|2[0-4][0-9]|1[0-9][0-9]|[1-9]?[0-9])){3}");
    private static final Pattern LABEL = Pattern.compile("[A-Za-z0-9]([A-Za-z0-9._-]| (?! ))*");
    /**
     * A host name: labels of 1 to 63 lowercase letters, digits and dashes (not at either end), at least two, the last
     * one letters only (so that no IPv4 address is a name); 4 to 253 characters in all.
     */
    private static final Pattern NAME = Pattern.compile("(?=.{4,253}$)([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63}");
    /** At most this many addresses taken from one name. */
    public static final int MAX_PER_NAME = 16;
    /** How often the names are resolved again. */
    static final Duration EVERY = Duration.ofMinutes(5);
    /** How long the addresses of a name that no longer resolves stay, from its last resolution. */
    public static final Duration KEPT = Duration.ofHours(24);
    /** A name's addresses, when they do not change, are confirmed in the file at most this often. */
    static final Duration CONFIRM = Duration.ofHours(1);
    /** What "everyone" writes in pf's table: every IPv4 and every IPv6 address. */
    public static final List<String> EVERY_ADDRESS = List.of("0.0.0.0/0", "::/0");

    /** Resolves a name; another one in the tests. */
    static Function<String, List<String>> resolver = MysqlClients::lookUp;
    /** The time now; another one in the tests. */
    static Supplier<Instant> clock = Instant::now;
    /** The names that did not resolve at their last check (the page says so). */
    private static final Set<String> FAILING = ConcurrentHashMap.newKeySet();

    /**
     * One entry: the address or network in its canonical form, or a host name with the addresses it had at its last
     * resolution and when (UTC, ISO 8601), and its label ("" if none).
     */
    public record Entry(String address, String label, List<String> resolved, String resolvedAt) {
        public Entry {
            resolved = List.copyOf(resolved);
            resolvedAt = resolvedAt == null ? "" : resolvedAt;
        }

        public Entry(String address, String label) {
            this(address, label, List.of(), "");
        }

        /** A host name, not an address or a network. */
        public boolean isName() {
            return MysqlClients.isName(address);
        }

        JSONObject json() {
            JSONObject o = new JSONObject().put("address", address).put("label", label);
            if (isName()) o.put("resolved", new JSONArray(resolved)).put("resolvedAt", resolvedAt);
            return o;
        }
    }

    /** The list and the choice "everyone", as saved. */
    record Saved(List<Entry> entries, boolean everyone) {}

    /** A host name of the list's shape (lowercase, at least two labels, the last one letters). Pure. */
    public static boolean isName(String text) {
        return text != null && NAME.matcher(text).matches();
    }

    /** Whether a name did not resolve at its last check. */
    public static boolean failing(String name) {
        return FAILING.contains(name);
    }

    /** What reading an address gave: the canonical form, or the key of the reason it was refused and a hint. */
    public record Parsed(String address, String error, String hint) {
        boolean ok() { return error == null; }
    }

    /**
     * The address or network as written, in its canonical form (IPv4 dotted, IPv6 short as RFC 5952, "/n" only when
     * it is a network), or why not. Pure: nothing here asks the DNS.
     */
    public static Parsed parse(String text) {
        if (text == null || text.isEmpty()) return new Parsed(null, "mysqlConf.clients.err.empty", "");
        if (isName(text)) return new Parsed(text, null, null);
        if (!text.equals(text.strip()) || text.length() > 43 || !text.matches("[0-9A-Fa-f:./]+"))
            return new Parsed(null, "mysqlConf.clients.err.chars", "");
        String addr = text, prefixText = null;
        int slash = text.indexOf('/');
        if (slash >= 0) {
            addr = text.substring(0, slash);
            prefixText = text.substring(slash + 1);
            if (!prefixText.matches("[0-9]{1,3}")) return new Parsed(null, "mysqlConf.clients.err.prefix", "");
        }
        byte[] bytes;
        boolean v6;
        if (IPV4.matcher(addr).matches()) {
            String[] p = addr.split("\\.");
            bytes = new byte[4];
            for (int i = 0; i < 4; i++) bytes[i] = (byte) Integer.parseInt(p[i]);
            v6 = false;
        } else {
            String s = HostLiteral.ipv6(addr);
            if (s == null || !addr.matches("[0-9A-Fa-f:]+")) return new Parsed(null, "mysqlConf.clients.err.address", "");
            try {
                bytes = java.net.Inet6Address.ofLiteral(s).getAddress();
            } catch (IllegalArgumentException e) {
                return new Parsed(null, "mysqlConf.clients.err.address", "");
            }
            v6 = true;
        }
        int max = v6 ? 128 : 32, min = v6 ? MIN_PREFIX_V6 : MIN_PREFIX_V4;
        int prefix = prefixText == null ? max : Integer.parseInt(prefixText);
        if (prefix < min || prefix > max) return new Parsed(null, "mysqlConf.clients.err.prefixRange", "/" + min + " - /" + max);
        byte[] network = bytes.clone();
        for (int bit = prefix; bit < max; bit++) network[bit / 8] &= (byte) ~(0x80 >>> (bit % 8));
        String canonical = text(network, v6) + (prefix == max ? "" : "/" + prefix);
        if (!java.util.Arrays.equals(network, bytes)) return new Parsed(null, "mysqlConf.clients.err.hostBits", canonical);
        return new Parsed(canonical, null, null);
    }

    private static String text(byte[] b, boolean v6) {
        if (v6) return HostLiteral.shortForm(b);
        return (b[0] & 0xff) + "." + (b[1] & 0xff) + "." + (b[2] & 0xff) + "." + (b[3] & 0xff);
    }

    /** A label: empty, or 1 to 40 of letters, digits, single spaces, . _ -, starting with a letter or a digit. Pure. */
    public static boolean validLabel(String label) {
        return label != null && (label.isEmpty() || label.length() <= 40 && label.equals(label.strip()) && LABEL.matcher(label).matches());
    }

    /**
     * The list now (empty if none, or unreadable: then nobody from outside). A file that cannot be read is put aside
     * (StateFiles), so that the next save does not write over the addresses a person may still need to read from it.
     */
    public static List<Entry> list() {
        return read().entries();
    }

    /** Whether everyone may reach MySQL from outside (the MySQL page's choice), instead of the list. */
    public static boolean everyone() {
        return read().everyone();
    }

    /**
     * The list and the choice, as saved: what this class would not accept is left out, so that a file edited by hand
     * cannot widen pf's table; "everyone" only when written as true. Unreadable: no entry and not everyone.
     */
    static Saved read() {
        List<Entry> out = new ArrayList<>();
        try {
            StateFiles.Read read = StateFiles.read(state);
            if (!read.found()) return new Saved(out, false);
            JSONArray a = read.state().optJSONArray("clients");
            for (int i = 0; a != null && i < a.length(); i++) {
                JSONObject o = a.optJSONObject(i);
                if (o == null) continue;
                Parsed p = parse(o.optString("address", ""));
                String label = o.optString("label", "");
                if (!p.ok() || !validLabel(label) || out.stream().anyMatch(e -> e.address().equals(p.address()))) continue;
                List<String> resolved = new ArrayList<>();
                String at = "";
                if (isName(p.address())) {
                    JSONArray r = o.optJSONArray("resolved");
                    for (int j = 0; r != null && j < r.length() && resolved.size() < MAX_PER_NAME; j++) {
                        // A name's addresses are single addresses: a network or a name written there is not taken.
                        Parsed q = parse(r.optString(j, ""));
                        if (q.ok() && !q.address().contains("/") && !isName(q.address()) && !resolved.contains(q.address()))
                            resolved.add(q.address());
                    }
                    at = instant(o.optString("resolvedAt", "")) == null ? "" : o.optString("resolvedAt");
                }
                out.add(new Entry(p.address(), label, resolved, at));
            }
            return new Saved(out, read.state().opt("everyone") instanceof Boolean b && b);
        } catch (Exception e) {
            LOGGER.warning("[MysqlClients] the list is not readable, nobody from outside until it is saved again: " + e.getMessage());
            return new Saved(new ArrayList<>(), false);
        }
    }

    private static Instant instant(String text) {
        try {
            return text == null || text.isEmpty() ? null : Instant.parse(text);
        } catch (java.time.format.DateTimeParseException e) {
            return null;
        }
    }

    /**
     * The IPv4 and IPv6 addresses of a name now, sorted, at most MAX_PER_NAME; empty if it has none or the DNS does not
     * answer. Addresses that say nothing about a client are left out: unspecified, loopback, link-local, multicast.
     */
    static List<String> lookUp(String name) {
        try {
            TreeSet<String> out = new TreeSet<>();
            for (InetAddress a : InetAddress.getAllByName(name)) {
                if (a.isAnyLocalAddress() || a.isLoopbackAddress() || a.isLinkLocalAddress() || a.isMulticastAddress()) continue;
                out.add(a instanceof Inet6Address ? HostLiteral.shortForm(a.getAddress()) : a.getHostAddress());
            }
            return out.stream().limit(MAX_PER_NAME).toList();
        } catch (UnknownHostException | SecurityException e) {
            return List.of();
        }
    }

    /** pf's file for the list: a comment, then one address or network per line. Pure. */
    static String tableText(List<Entry> entries) {
        return tableText(entries, false);
    }

    /**
     * pf's file: a comment, then one address or network per line, each once: the list's addresses and networks and
     * its names' addresses; with everyone, every IPv4 and IPv6 address instead. Pure.
     */
    static String tableText(List<Entry> entries, boolean everyone) {
        StringBuilder b = new StringBuilder("# The addresses MySQL accepts from outside, written by " + Product.NAME
                + " from the MySQL page (Remote connections). Edit them there.\n");
        LinkedHashSet<String> lines = new LinkedHashSet<>();
        if (everyone) {
            b.append("# Everyone: every IPv4 and IPv6 address, the MySQL page's choice.\n");
            lines.addAll(EVERY_ADDRESS);
        } else {
            for (Entry e : entries) {
                if (e.isName()) lines.addAll(e.resolved());
                else lines.add(e.address());
            }
        }
        for (String line : lines) b.append(line).append('\n');
        return b.toString();
    }

    /** The list saved, pf's file written, pf's table replaced if pf holds it; what was done, for the log. */
    static String save(List<Entry> entries, boolean everyone) throws IOException {
        JSONArray a = new JSONArray();
        for (Entry e : entries) a.put(e.json());
        AtomicReplace.lines(state, List.of(new JSONObject().put("clients", a).put("everyone", everyone).toString(2)), "rw-------");
        AtomicReplace.lines(tableFile, List.of(tableText(entries, everyone).split("\n")), "rw-r--r--");
        return reloadPfTable();
    }

    /**
     * Added to the list: {"success": true}, or {"success": false, "errorKey": the page's text, "hint": ...}. A name is
     * resolved now: one with no address is refused. The DNS question is asked outside the lock, so that a slow resolver
     * never holds up the page's other actions; what it checked before is checked again under the lock.
     */
    public static JSONObject add(String address, String label) {
        Parsed p = parse(address);
        if (!p.ok()) return refusal(p.error(), p.hint());
        if (!validLabel(label)) return refusal("mysqlConf.clients.err.label", "");
        JSONObject no = notAddable(read().entries(), p.address());
        if (no != null) return no;
        Entry entry = new Entry(p.address(), label);
        if (entry.isName()) {
            List<String> found = resolver.apply(p.address());
            if (found.isEmpty()) return refusal("mysqlConf.clients.err.nameUnresolved", p.address());
            entry = new Entry(p.address(), label, found, now().toString());
        }
        return addResolved(entry);
    }

    private static synchronized JSONObject addResolved(Entry entry) {
        Saved saved = read();
        JSONObject no = notAddable(saved.entries(), entry.address());
        if (no != null) return no;
        List<Entry> now = new ArrayList<>(saved.entries());
        now.add(entry);
        if (entry.isName()) FAILING.remove(entry.address());
        return saved(now, saved.everyone(), "added " + entry.address() + (entry.isName() ? " (" + String.join(", ", entry.resolved()) + ")" : ""))
                .put("address", entry.address());
    }

    /** Already in the list, or the list full: the refusal; null if it can be added. */
    private static JSONObject notAddable(List<Entry> entries, String address) {
        if (entries.stream().anyMatch(e -> e.address().equals(address))) return refusal("mysqlConf.clients.err.twice", address);
        if (entries.size() >= MAX) return refusal("mysqlConf.clients.err.many", String.valueOf(MAX));
        return null;
    }

    /** Removed from the list (by its canonical address, or its name). */
    public static synchronized JSONObject remove(String address) {
        Parsed p = parse(address);
        if (!p.ok()) return refusal(p.error(), p.hint());
        Saved saved = read();
        List<Entry> now = new ArrayList<>(saved.entries());
        if (!now.removeIf(e -> e.address().equals(p.address()))) return refusal("mysqlConf.clients.err.absent", p.address());
        FAILING.remove(p.address());
        return saved(now, saved.everyone(), "removed " + p.address()).put("address", p.address());
    }

    /** Everyone, or the list: only pf's table changes; {"success", "changed"}. */
    public static synchronized JSONObject setEveryone(boolean everyone) {
        Saved saved = read();
        if (saved.everyone() == everyone) return new JSONObject().put("success", true).put("changed", false);
        return saved(saved.entries(), everyone, everyone ? "everyone chosen" : "the list chosen instead of everyone").put("changed", true);
    }

    private static Instant now() {
        return clock.get().truncatedTo(ChronoUnit.SECONDS);
    }

    /**
     * The names resolved again; pf's table follows when their addresses changed, or when a name has not resolved for
     * KEPT. What changed, for the log ("" if nothing). Never throws.
     */
    public static String refreshNames() {
        // The DNS questions outside the lock (add): a slow resolver never holds up the page's add, remove and choice.
        Map<String, List<String>> answers = new HashMap<>();
        for (Entry e : read().entries()) if (e.isName()) answers.put(e.address(), resolver.apply(e.address()));
        return answers.isEmpty() ? "" : followAnswers(answers);
    }

    /** The answers applied to the list as it is now: a name removed meanwhile stays removed, one added meanwhile waits. */
    private static synchronized String followAnswers(Map<String, List<String>> answers) {
        Saved saved = read();
        Instant t = now();
        List<Entry> next = new ArrayList<>();
        boolean write = false;
        StringBuilder said = new StringBuilder();
        for (Entry e : saved.entries()) {
            List<String> found = answers.get(e.address());
            if (!e.isName() || found == null) {
                next.add(e);
                continue;
            }
            Instant at = instant(e.resolvedAt());
            if (!found.isEmpty()) {
                if (FAILING.remove(e.address())) LOGGER.info("[MysqlClients] " + e.address() + " resolves again");
                if (!found.equals(e.resolved())) {
                    said.append("; ").append(e.address()).append(" now ").append(String.join(", ", found)).append(" (before: ")
                            .append(e.resolved().isEmpty() ? "none" : String.join(", ", e.resolved())).append(')');
                    next.add(new Entry(e.address(), e.label(), found, t.toString()));
                    write = true;
                } else if (at == null || at.plus(CONFIRM).isBefore(t)) {
                    next.add(new Entry(e.address(), e.label(), found, t.toString()));
                    write = true;
                } else next.add(e);
                continue;
            }
            boolean first = FAILING.add(e.address());
            if (!e.resolved().isEmpty() && (at == null || !at.plus(KEPT).isAfter(t))) {
                said.append("; ").append(e.address()).append(" has not resolved since ").append(at == null ? "?" : at)
                        .append(": its addresses ").append(String.join(", ", e.resolved())).append(" removed");
                next.add(new Entry(e.address(), e.label(), List.of(), e.resolvedAt()));
                write = true;
            } else {
                if (first) LOGGER.info("[MysqlClients] " + e.address() + " does not resolve now: "
                        + (e.resolved().isEmpty() ? "it has no address in pf's table" : "its addresses stay until " + at.plus(KEPT)));
                next.add(e);
            }
        }
        if (!write) return "";
        try {
            String pf = save(next, saved.everyone());
            if (said.length() > 0) LOGGER.info("[MysqlClients] DONE: names resolved again" + said + pf);
            return said.toString();
        } catch (IOException ex) {
            LOGGER.warning("[MysqlClients] names resolved again, not saved: " + ex.getMessage());
            return "";
        }
    }

    private static final Object LOCK = new Object();
    private static ScheduledExecutorService scheduler;

    /** In the panel the service starts: the names resolved again every EVERY, the first time a minute after the start. */
    public static void start() {
        synchronized (LOCK) {
            if (scheduler != null) return;
            scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "mysql-client-names");
                t.setDaemon(true);
                return t;
            });
            scheduler.scheduleWithFixedDelay(() -> {
                try {
                    refreshNames();
                } catch (Throwable e) {
                    // Throwable: what leaves a periodic task stops all its later runs (PeriodicTasksTest).
                    LOGGER.log(Level.WARNING, "[MysqlClients] names not resolved again: " + e.getClass().getSimpleName(), e);
                }
            }, 60, EVERY.toSeconds(), TimeUnit.SECONDS);
        }
    }

    private static JSONObject saved(List<Entry> entries, boolean everyone, String what) {
        try {
            String pf = save(entries, everyone);
            LOGGER.info("[MysqlClients] " + what + ": " + (everyone ? "every address may reach MySQL from outside (everyone; "
                    + entries.size() + " entries kept in the list)" : entries.size() + " entries may reach MySQL from outside") + pf);
            return new JSONObject().put("success", true);
        } catch (IOException e) {
            LOGGER.warning("[MysqlClients] not saved: " + e.getMessage());
            return new JSONObject().put("success", false).put("errorKey", "mysqlConf.clients.err.notSaved");
        }
    }

    private static JSONObject refusal(String key, String hint) {
        return new JSONObject().put("success", false).put("errorKey", key).put("hint", hint == null ? "" : hint);
    }

    /** At every start, before pf is written: pf's file as the list says (an empty table if there is no list yet). */
    public static synchronized void ensureAtBoot() {
        try {
            Saved saved = read();
            String want = tableText(saved.entries(), saved.everyone());
            if (Files.isRegularFile(tableFile, LinkOption.NOFOLLOW_LINKS) && want.equals(Files.readString(tableFile, StandardCharsets.UTF_8))) return;
            AtomicReplace.lines(tableFile, List.of(want.split("\n")), "rw-r--r--");
            LOGGER.info("[MysqlClients] DONE: " + tableFile + " written (" + (saved.everyone() ? "everyone"
                    : saved.entries().size() + " entries may reach MySQL from outside") + ")");
        } catch (Exception e) {
            LOGGER.log(org.daemoxcp.web.util.LinkTarget.level(e), "[MysqlClients] pf's file not written: " + e.getMessage());
        }
    }

    /** False only in the tests: they never touch the kernel's table. */
    static boolean touchPf = true;

    /** The list into pf's table, if pf holds it; the rest of pf is not touched. */
    static String reloadPfTable() {
        if (!touchPf || !Files.isExecutable(Path.of("/sbin/pfctl"))) return "";
        if (!Shell.run(Duration.ofSeconds(15), "/sbin/pfctl", "-t", PF_TABLE, "-T", "show").success()) return "; pf has no such table yet";
        Shell.Result r = Shell.run(Duration.ofSeconds(30), "/sbin/pfctl", "-t", PF_TABLE, "-T", "replace", "-f", tableFile.toString());
        return r.success() ? "; pf's table replaced" : "; pf's table NOT replaced (" + r.outputTrim() + ")";
    }
}
