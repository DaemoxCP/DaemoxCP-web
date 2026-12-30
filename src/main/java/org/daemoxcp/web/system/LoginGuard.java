package org.daemoxcp.web.system;

import org.daemoxcp.web.security.BanList;
import org.daemoxcp.web.security.BanPorts;
import org.daemoxcp.web.security.PfPolicy;
import org.daemoxcp.web.util.Shell;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What the Fail2ban page reads and changes (28/12/2026): after how many wrong sign-ins an address is banned and for how
 * long, whether SSH is closed to it too, the addresses never banned, and everybody banned now, by whom and until when.
 *
 * <p>The numbers are fail2ban's own, in the panel's section of {@code jail.local}, and stay readable and changeable by
 * hand: the panel writes the one value it was asked to change ({@link JailSection}), asks fail2ban what it would read
 * ({@code fail2ban-client -d}), puts the file back when that is not the number asked for (another file says otherwise, or
 * the file is refused), and only then has fail2ban read that jail again. Measured with fail2ban 1.1.1 on FreeBSD 15.1:
 * {@code reload <jail>} takes the numbers and the never-banned addresses and keeps the bans; the ports of the pf action
 * change only with {@code reload --restart <jail>}, which gives its bans back to pf and to the panel's list.
 *
 * <p>The bans of one address for a time of its own are {@link AddressBans}: fail2ban has one time for a whole jail.
 */
public final class LoginGuard {

    private static final Logger LOGGER = Logger.getLogger(LoginGuard.class.getName());

    private LoginGuard() {}

    /** The limits of the three numbers, the same as DaemoxCP Mail's. */
    public static final int MOST_TRIES = 100;
    public static final long SHORTEST_WINDOW = 30, LONGEST_WINDOW = 86_400;

    /** fail2ban-client with these arguments. A variable only so that the tests have a fail2ban of their own. */
    static Function<List<String>, Shell.Result> client = arguments -> {
        List<String> command = new ArrayList<>(List.of(Fail2ban.CLIENT));
        command.addAll(arguments);
        return Shell.run(Duration.ofSeconds(60), command.toArray(String[]::new));
    };
    static Supplier<Boolean> installed = () -> Files.isExecutable(Path.of(Fail2ban.CLIENT));
    /** The ports sshd listens on. */
    static Supplier<SortedSet<Integer>> sshPorts = PfPolicy::sshPorts;
    /** This machine's own addresses. */
    static Supplier<List<String>> ownAddresses = LoginGuard::interfaces;
    /** fail2ban writes its times in the server's zone. */
    static Supplier<ZoneId> zone = ZoneId::systemDefault;

    /** What did not go: the last part of its text's key, and what the text says of it. */
    public static final class Refused extends Exception {
        public final String key;
        public final transient Map<String, Object> values;
        Refused(String key, Map<String, Object> values) {
            super(key);
            this.key = key;
            this.values = values;
        }
        Refused(String key) { this(key, Map.of()); }
    }

    // ---------- the jail as fail2ban reads it ----------

    /**
     * What fail2ban would read for the panel's jail, from its own dump: its files together, the defaults too. Null when
     * it refuses its files, or has no such jail.
     */
    static Map<String, List<String>> read(String dump) {
        return JailDump.of(dump, Fail2ban.JAIL);
    }

    private static Map<String, List<String>> dump() {
        Shell.Result r = client.apply(List.of("-d"));
        return r.success() ? read(r.output()) : null;
    }

    /** A time as fail2ban's files write it (3600, 10m, 1d 12h) in seconds; null when fail2ban cannot read it. */
    static Long seconds(Map<String, List<String>> jail, String key) {
        List<String> v = jail.get(key);
        if (v == null || v.isEmpty()) return null;
        String s = v.getLast();
        if (!s.matches("-?[0-9]{1,18}")) {
            Shell.Result r = client.apply(List.of("--str2sec", s));
            s = r.success() ? r.outputTrim() : "";
        }
        return s.matches("-?[0-9]{1,18}") ? Long.valueOf(s) : null;
    }

    // ---------- SSH and the bans ----------

    /** pf's line of the panel's jail; null without one, or with more than one. */
    static String pfLine(String jailLocal) { return BanPorts.pfLine(jailLocal, Fail2ban.JAIL); }

    static String pfLine(SortedSet<Integer> open) { return BanPorts.written(Fail2ban.JAIL, BanPorts.EVERY, open); }

    /** The ports the panel's bans leave open, by the choice in the jail: none when SSH is closed too, or without a jail. */
    static SortedSet<Integer> sshPortsLeftOpen() {
        return BanPorts.leftOpen(pfLine(jailText()), sshPorts.get());
    }

    /** What the panel writes above the action, so that the file says what it does. */
    static List<String> actionComment(SortedSet<Integer> open) {
        List<String> out = new ArrayList<>(open.isEmpty()
                ? List.of("# Every TCP port is closed to a banned address, SSH included: from there nobody signs in to the server.")
                : List.of("# Every TCP port but " + ports(open) + " (SSH) is closed to a banned address: from there SSH still answers.",
                "# If sshd changes port, choose again on the panel's Fail2ban page, or change it here."));
        out.addAll(PANEL_LIST_COMMENT);
        return out;
    }

    static final List<String> PANEL_LIST_COMMENT = List.of(
            "# The second action hands the same addresses to the panel itself: when its name goes",
            "# through Cloudflare's proxy, pf only sees Cloudflare's addresses (" + BannedAddresses.FILE + ").");

    private static String ports(SortedSet<Integer> ports) {
        return String.join(", ", ports.stream().map(String::valueOf).toList());
    }

    /** The comments above the action the panel wrote, in any version: replaced by the ones of now. */
    static boolean oursAboveAction(String line) {
        return PANEL_LIST_COMMENT.contains(line) || line.startsWith("# Every TCP port ") || line.startsWith("# If sshd changes port, ")
                || line.startsWith("#   action = pf[name=" + Fail2ban.JAIL + ", port=\"")
                || List.of("# actiontype=<allports>: ALL the ports are blocked, not only the panel's.",
                "# Whoever was caught guessing the administration credentials has nothing",
                "# to do on the other ports either. The price is that an hour of blocking",
                "# takes SSH away too, from anyone: to limit it to the panel's port only,",
                "# change this line to").contains(line);
    }

    // ---------- changes ----------

    private static String jailText() {
        return Files.isRegularFile(Fail2ban.jailLocal) ? Fail2ban.read(Fail2ban.jailLocal) : null;
    }

    /** The panel's section, or why it cannot be changed. */
    private static String section() throws Refused {
        if (!installed.get()) throw new Refused("notInstalled");
        String text = jailText();
        if (text == null) throw new Refused(Files.exists(Fail2ban.jailLocal) ? "notRead" : "noJail", Map.of("file", Fail2ban.JAIL_LOCAL));
        if (!JailSection.has(text, Fail2ban.JAIL)) throw new Refused("noJail", Map.of("file", Fail2ban.JAIL_LOCAL));
        return text;
    }

    /** What fail2ban must read after a change: true when it does. */
    private interface Reads { boolean as(Map<String, List<String>> jail); }

    /**
     * The file written, asked back to fail2ban, and read by it: or everything as it was. {@code restart}: the jail starts
     * again, for its action; its bans are kept.
     */
    private static void change(String before, String after, Reads reads, boolean restart) throws Refused, IOException {
        if (!after.equals(before)) {
            AtomicReplace.textKeepingRights(Fail2ban.jailLocal, after, "rw-r--r--");
            Shell.Result r = client.apply(List.of("-d"));
            Map<String, List<String>> jail = r.success() ? read(r.output()) : null;
            if (jail == null || !reads.as(jail)) {
                AtomicReplace.textKeepingRights(Fail2ban.jailLocal, before, "rw-r--r--");
                if (jail == null) throw new Refused("fileRefused", Map.of("said", last(r.outputTrim())));
                throw new Refused("elsewhere", Map.of("jail", Fail2ban.JAIL));
            }
        }
        if (!running()) return;
        Shell.Result r = client.apply(restart ? List.of("reload", "--restart", Fail2ban.JAIL) : List.of("reload", Fail2ban.JAIL));
        if (r.success()) return;
        AtomicReplace.textKeepingRights(Fail2ban.jailLocal, before, "rw-r--r--");
        client.apply(List.of("reload", "--restart", Fail2ban.JAIL));
        throw new Refused("notTaken", Map.of("said", last(r.outputTrim())));
    }

    private static String last(String said) {
        return said.length() <= 300 ? said : said.substring(said.length() - 300);
    }

    static boolean running() {
        return client.apply(List.of("ping")).success();
    }

    /** After {@code tries} refusals in {@code window} seconds an address is banned for {@code lasts} seconds. */
    public static synchronized void numbers(int tries, long window, long lasts) throws Refused, IOException {
        if (tries < 1 || tries > MOST_TRIES) throw new Refused("tries", Map.of("most", MOST_TRIES));
        if (window < SHORTEST_WINDOW || window > LONGEST_WINDOW) throw new Refused("window");
        if (lasts < BanList.SHORTEST || lasts > BanList.LONGEST) throw new Refused("lasts");
        String before = section(), after = before;
        after = JailSection.with(after, Fail2ban.JAIL, "maxretry", List.of("" + tries));
        after = JailSection.with(after, Fail2ban.JAIL, "findtime", List.of("" + window));
        after = JailSection.with(after, Fail2ban.JAIL, "bantime", List.of("" + lasts));
        change(before, after, jail -> jail.getOrDefault("maxretry", List.of()).equals(List.of("" + tries))
                && jail.getOrDefault("findtime", List.of()).equals(List.of("" + window))
                && jail.getOrDefault("bantime", List.of()).equals(List.of("" + lasts)), false);
    }

    /** SSH closed to a banned address too, or left as it is for everyone. */
    public static synchronized void ssh(boolean closed) throws Refused, IOException {
        String before = section(), line = pfLine(before);
        SortedSet<Integer> ssh = sshPorts.get();
        if (BanPorts.choice(Fail2ban.JAIL, line, ssh).equals("other")) throw new Refused("ownAction", Map.of("file", Fail2ban.JAIL_LOCAL));
        if (!closed && ssh.isEmpty()) throw new Refused("noSshd");
        SortedSet<Integer> open = closed ? new TreeSet<>() : ssh;
        List<String> action = new ArrayList<>(JailSection.value(before, Fail2ban.JAIL, "action"));
        action.replaceAll(l -> l.equals(line) ? pfLine(open) : l);
        String after = JailSection.with(before, Fail2ban.JAIL, "action", action);
        after = JailSection.withComment(after, Fail2ban.JAIL, "action", LoginGuard::oursAboveAction, actionComment(open));
        change(before, after, jail -> jail.getOrDefault("addaction", List.of()).contains("pf"), true);
        if (running()) Fail2ban.syncBanned();
        AddressBans.refresh(true);
    }

    // ---------- the addresses never banned ----------

    /** The machine itself, written by the panel in every jail: the page shows them and does not take them away. */
    private static final List<String> ALWAYS = List.of("127.0.0.0/8", "127.0.0.1/8", "127.0.0.1", "::1");

    /** The never-banned addresses as fail2ban reads them; empty without fail2ban, null when it did not say. */
    static List<String> never() {
        if (!installed.get()) return List.of();
        Shell.Result r = client.apply(List.of("-d"));
        if (!r.success()) return null;
        Map<String, List<String>> jail = read(r.output());
        return jail == null ? List.of() : jail.getOrDefault("addignoreip", List.of());
    }

    /** An address nobody bans any more: not fail2ban on the panel's and FTP's sign-ins, not the page. Its bans end. */
    public static synchronized String neverAdd(String address) throws Refused, IOException {
        BanList.Read r = BanList.read(address);
        if (!r.ok()) throw new Refused("address." + r.refused(), Map.of("hint", r.hint()));
        String before = section();
        Map<String, List<String>> jail = dump();
        if (jail == null) throw new Refused("fileRefused", Map.of("said", ""));
        List<String> now = new ArrayList<>(jail.getOrDefault("addignoreip", List.of()));
        if (now.contains(r.address())) throw new Refused("neverAlready", Map.of("address", r.address()));
        if (now.size() >= BanList.MAX) throw new Refused("full", Map.of("most", BanList.MAX));
        now.add(r.address());
        // A network banned by hand around it would keep it out all the same: that one is the administrator's to end first.
        List<Banned> bans = banned().bans();
        for (Banned b : bans) if (BanList.meet(r.address(), b.address()) && !BanList.within(b.address(), r.address()))
            throw new Refused("neverInside", Map.of("address", r.address(), "network", b.address()));
        never(before, now);
        for (Banned b : bans) if (BanList.within(b.address(), r.address())) unban(b.address());
        return r.address();
    }

    public static synchronized String neverRemove(String address) throws Refused, IOException {
        String before = section();
        Map<String, List<String>> jail = dump();
        if (jail == null) throw new Refused("fileRefused", Map.of("said", ""));
        List<String> now = new ArrayList<>(jail.getOrDefault("addignoreip", List.of()));
        if (ALWAYS.contains(address)) throw new Refused("neverAlways");
        if (!now.remove(address)) throw new Refused("neverNot");
        never(before, now);
        return address;
    }

    private static void never(String before, List<String> now) throws Refused, IOException {
        String after = JailSection.with(before, Fail2ban.JAIL, "ignoreip", List.of(String.join(" ", now)));
        after = JailSection.withComment(after, Fail2ban.JAIL, "ignoreip",
                l -> l.equals("# Never blocked, whatever it does: the machine itself.") || l.startsWith("# Never banned, "),
                List.of("# Never banned, whatever they do: the machine itself, and the addresses added here or on the Fail2ban page."));
        change(before, after, jail -> jail.getOrDefault("addignoreip", List.of()).equals(now), false);
        FtpGuard.neverChanged();
    }

    // ---------- who is banned ----------

    /** One banned address: by which jail ("" for a ban by hand), since when, until when (null: for ever), the note. */
    public record Banned(String address, String jail, Instant since, Instant until, String note) {}

    /** Everybody banned now, and the jails that did not give their list: what is not read is never "nobody". */
    public record All(List<Banned> bans, List<String> notRead) {}

    private static final Pattern WITH_TIME = Pattern.compile(
            "(\\S+)\\s+(\\d{4}-\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d) \\+ (-?\\d{1,18}) = .*");
    private static final DateTimeFormatter LOCAL = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** A jail's list ({@code get <jail> banip --with-time}); null when a line is not understood. */
    static List<Banned> list(String jail, String said, ZoneId zone) {
        List<Banned> out = new ArrayList<>();
        for (String line : said.split("\n")) {
            if (line.isBlank()) continue;
            Matcher m = WITH_TIME.matcher(line.strip());
            if (!m.matches()) return null;
            Instant since = LocalDateTime.parse(m.group(2), LOCAL).atZone(zone).toInstant();
            long lasts = Long.parseLong(m.group(3));
            out.add(new Banned(m.group(1), jail, since, lasts < 0 ? null : since.plusSeconds(lasts), ""));
        }
        return out;
    }

    /** The jails' names, from {@code fail2ban-client status}. */
    static List<String> jails(String status) {
        for (String line : status.split("\n")) {
            int at = line.indexOf("Jail list:");
            if (at >= 0) return Arrays.stream(line.substring(at + "Jail list:".length()).split(",")).map(String::strip)
                    .filter(j -> j.matches("[A-Za-z0-9._-]{1,64}")).toList();
        }
        return List.of();
    }

    static All banned() {
        List<Banned> out = new ArrayList<>();
        for (BanList.Ban b : AddressBans.list()) out.add(new Banned(b.address(), "", b.since(), b.until(), b.note()));
        List<String> notRead = new ArrayList<>();
        if (installed.get() && running()) {
            Shell.Result status = client.apply(List.of("status"));
            if (!status.success()) notRead.add("fail2ban");
            else for (String jail : jails(status.output())) {
                Shell.Result r = client.apply(List.of("get", jail, "banip", "--with-time"));
                List<Banned> of = r.success() ? list(jail, r.output(), zone.get()) : null;
                if (of == null) notRead.add(jail);
                else out.addAll(of);
            }
        }
        return new All(out, notRead);
    }

    /** The jails of the panel's own sign-ins: a ban by hand of one address takes the place of theirs. */
    private static final List<String> PANEL_JAILS = List.of(Fail2ban.JAIL, FtpGuard.JAIL);

    /**
     * An address banned for so many seconds (0: for ever). The ban it had from the panel's own jails gives way: the time
     * chosen is the one that counts. Another jail's stays: it guards something else. The address as it is kept.
     */
    public static synchronized String ban(String address, long seconds, String note, String you) throws Refused, IOException {
        BanList.Read r = BanList.read(address);
        if (!r.ok()) throw new Refused("address." + r.refused(), Map.of("hint", r.hint()));
        if (seconds != 0 && (seconds < BanList.SHORTEST || seconds > BanList.LONGEST)) throw new Refused("lasts");
        if (!BanList.validNote(note)) throw new Refused("note");
        List<String> proxies = new ArrayList<>(CloudflareRanges.v4());
        proxies.addAll(CloudflareRanges.v6());
        List<String> never = never();
        // Not read is not "none": the address could be one that must never be banned.
        if (never == null) throw new Refused("neverNotRead");
        String why = BanList.mustNot(r.address(), you, ownAddresses.get(), proxies, never);
        if (why != null) throw new Refused("not." + why, Map.of("address", r.address()));
        String full = AddressBans.add(r.address(), seconds, note);
        if (full != null) throw new Refused("full", Map.of("most", BanList.MAX));
        if (installed.get() && running())
            for (Banned b : banned().bans())
                if (PANEL_JAILS.contains(b.jail()) && BanList.meet(r.address(), b.address()))
                    client.apply(List.of("set", b.jail(), "unbanip", b.address()));
        return r.address();
    }

    /** The same for an address the page names: one that is banned now. */
    public static List<String> unbanAsked(String address) throws Refused, IOException {
        if (banned().bans().stream().noneMatch(b -> b.address().equals(address))) throw new Refused("notBanned");
        return unban(address);
    }

    /** Every ban of this address ended, by hand and of every jail. The bans of a network it is in, left. */
    static synchronized List<String> unban(String address) throws IOException {
        AddressBans.remove(address);
        if (installed.get() && running()) client.apply(List.of("unban", address));
        SiteBans.follow();
        List<String> still = new ArrayList<>();
        for (Banned b : banned().bans()) if (BanList.meet(b.address(), address)) still.add(b.address());
        return still;
    }

    // ---------- the page ----------

    private static List<String> interfaces() {
        List<String> out = new ArrayList<>();
        try {
            for (java.net.NetworkInterface n : Collections.list(java.net.NetworkInterface.getNetworkInterfaces()))
                for (java.net.InetAddress a : Collections.list(n.getInetAddresses())) {
                    String s = a.getHostAddress();
                    out.add(s.indexOf('%') < 0 ? s : s.substring(0, s.indexOf('%')));
                }
        } catch (java.net.SocketException e) {
            LOGGER.warning("[LoginGuard] this machine's addresses not read: " + e.getClass().getSimpleName());
        }
        return out;
    }

    /** Everything the page shows; it changes nothing. {@code you}: the address of who asks. */
    public static JSONObject status(String you) {
        JSONObject out = new JSONObject().put("success", true).put("you", you == null ? "" : you);
        boolean there = installed.get();
        boolean at = there && running();
        out.put("installed", there).put("running", at).put("refused", there && !at ? org.daemoxcp.web.security.Fail2banRefusal.now() : "");
        String text = jailText();
        Map<String, List<String>> jail = there ? dump() : null;
        JSONObject guard = new JSONObject().put("file", Fail2ban.JAIL_LOCAL).put("jail", Fail2ban.JAIL)
                .put("read", jail != null && text != null && JailSection.has(text, Fail2ban.JAIL));
        if (guard.getBoolean("read")) {
            Long tries = seconds(jail, "maxretry"), window = seconds(jail, "findtime"), lasts = seconds(jail, "bantime");
            String line = pfLine(text);
            SortedSet<Integer> ssh = sshPorts.get(), open = BanPorts.leftOpen(line, ssh);
            guard.put("tries", tries == null ? JSONObject.NULL : tries).put("window", window == null ? JSONObject.NULL : window)
                    .put("lasts", lasts == null ? JSONObject.NULL : lasts)
                    .put("ssh", BanPorts.choice(Fail2ban.JAIL, line, ssh)).put("sshPorts", new JSONArray(ssh)).put("leftOpen", new JSONArray(open))
                    .put("action", line == null ? "" : line);
            JSONArray never = new JSONArray();
            for (String a : jail.getOrDefault("addignoreip", List.of()))
                never.put(new JSONObject().put("address", a).put("always", ALWAYS.contains(a)));
            out.put("never", never);
        }
        out.put("guard", guard);
        All all = banned();
        JSONArray bans = new JSONArray();
        for (Banned b : all.bans())
            bans.put(new JSONObject().put("address", b.address()).put("jail", b.jail()).put("note", b.note())
                    .put("since", b.since() == null ? JSONObject.NULL : b.since().toString())
                    .put("until", b.until() == null ? JSONObject.NULL : b.until().toString()));
        boolean pfOn = Fail2ban.pfActive();
        return out.put("bans", bans).put("notRead", new JSONArray(all.notRead())).put("now", Instant.now().toString())
                .put("strange", new JSONArray(AddressBans.strange())).put("byHandFile", AddressBans.file.toString())
                .put("pf", pfOn).put("ipfw", !pfOn && InTheWay.ipfw()).put("rulesFile", InTheWay.rulesFile()).put("anchor", pfOn && Fail2ban.anchorLoaded())
                .put("letInBefore", new JSONArray(pfOn ? Fail2ban.letInBeforeBans() : List.of()))
                .put("handTable", AddressBans.TABLE).put("handAnchor", AddressBans.anchor)
                .put("sites", SiteBans.status());
    }
}
