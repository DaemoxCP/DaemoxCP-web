package org.daemoxcp.web.system;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.daemoxcp.web.security.BanList;
import org.daemoxcp.web.security.BanPorts;
import org.daemoxcp.web.util.LinkTarget;
import org.daemoxcp.web.util.Shell;

/**
 * The bans by hand of the Fail2ban page (28/12/2026): {@link BanList}'s file, pf and the panel's own refusal.
 *
 * <p>In pf they are an anchor of their own under {@code f2b/}, the one {@code pf.conf} already lets decide before every
 * other rule: nothing of pf.conf changes, and the administrator's rules stay as they are. Measured on FreeBSD 15.1: the
 * anchor stays through {@code pfctl -f /etc/pf.conf}, {@code service pf restart} and a restart of fail2ban; a restart of
 * the machine empties it, and the panel's start fills it again. They work with fail2ban off, and without it.
 *
 * <p>Behind Cloudflare pf sees Cloudflare's addresses, so the panel refuses them itself ({@link BannedAddresses}), and
 * nginx for the sites ({@link SiteBans}), unless the page's choice leaves the sites out.
 *
 * <p>Every {@link #EVERY} the panel looks at the file and at the clock: a ban that ended goes away, a line added or taken
 * away by hand counts. With the panel stopped, a ban in pf waits for its start to end: it never ends too soon.
 */
public final class AddressBans {

    private static final Logger LOGGER = Logger.getLogger(AddressBans.class.getName());

    private AddressBans() {}

    static final String TABLE = "daemoxcp_by_hand";
    /** A variable only so that the test with pf itself has an anchor of its own. */
    static String anchor = "f2b/daemoxcp-by-hand";
    static final Duration EVERY = Duration.ofSeconds(20);

    // Variables only so that the tests use a folder, a pf and a clock of their own.
    static Path file = Path.of(RcService.DATA_DIR, "banned-by-hand.list");
    static Supplier<Instant> clock = Instant::now;
    /** pf's rules of the anchor, in place of the ones it had; null when done, else what pfctl said. */
    static java.util.function.UnaryOperator<String> pf = AddressBans::load;

    /**
     * What the kernel holds of ours: the addresses in the table that the anchor's rules block; null with no such rule.
     * Both are looked at: a rule can be there with its table emptied, and then it blocks nobody (28/12/2026).
     */
    static Supplier<List<String>> held = () -> !Shell.run(Duration.ofSeconds(15), "/sbin/pfctl", "-a", anchor, "-sr").output().contains(TABLE) ? null
            : Shell.run(Duration.ofSeconds(15), "/sbin/pfctl", "-a", anchor, "-t", TABLE, "-T", "show").output().lines()
                    .map(l -> BanList.read(l.strip())).filter(BanList.Read::ok).map(BanList.Read::address).toList();

    /** Whether pf blocks exactly these. */
    private static boolean inPf(List<String> addresses) {
        List<String> there = held.get();
        return there == null ? addresses.isEmpty() : !addresses.isEmpty() && java.util.Set.copyOf(there).equals(java.util.Set.copyOf(addresses));
    }

    private static String loaded = null;
    private static volatile List<BanList.Ban> on = List.of();
    private static volatile List<String> strange = List.of();

    static String head() {
        return "# " + Product.WRITTEN + ": the addresses banned by hand from the Fail2ban page, one on each line.\n"
                + "# After the address: until when (UTC) or \"for ever\", since when, and the note.\n"
                + "# To change it by hand: add a line, or take one away, and within half a minute it counts.\n";
    }

    // Byte for byte, whatever a hand wrote in it: ISO 8859-1 has a character for each, and gives the same bytes back.
    private static String text() throws IOException {
        // A link to a list of somebody's is that list; where others than root can change it, it is not read, and that is not "nobody".
        return Files.isRegularFile(file) ? Files.readString(LinkTarget.of(file), StandardCharsets.ISO_8859_1) : "";
    }

    private static void write(String text) throws IOException {
        AtomicReplace.bytesKeepingRights(file, text.getBytes(StandardCharsets.ISO_8859_1), "rw-------");
    }

    /** The bans on now. */
    public static List<BanList.Ban> list() {
        return BanList.on(on, clock.get());
    }

    /** The file's lines that are not an address, made comments: the page shows them. */
    static List<String> strange() {
        return strange;
    }

    /** An address banned for so many seconds (0: for ever), in place of the ban by hand it had. Null, or what went wrong. */
    static synchronized String add(String address, long seconds, String note) throws IOException {
        String before = BanList.tidy(text(), clock.get());
        List<BanList.Ban> bans = BanList.parse(before);
        if (bans.size() >= BanList.MAX && bans.stream().noneMatch(b -> b.address().equals(address))) return "full";
        write(BanList.with(before, head(), BanList.ban(address, seconds, note, clock.get())));
        refresh(true);
        SiteBans.follow();
        closeConnections(address, LoginGuard.sshPortsLeftOpen());
        return null;
    }

    /** The ban by hand of this address, or of this network, taken away. False when it had none. */
    static synchronized boolean remove(String address) throws IOException {
        String before = text(), after = BanList.without(before, address);
        if (after.equals(before)) return false;
        write(after);
        refresh(true);
        SiteBans.follow();
        return true;
    }

    /**
     * The file, the clock and pf brought together. {@code now}: a change was just made; otherwise the look of every
     * {@link #EVERY}, which also puts the rules back when pf lost them.
     */
    static synchronized void refresh(boolean now) throws IOException {
        String before = text(), text = BanList.tidy(before, clock.get());
        List<BanList.Ban> still = BanList.parse(text);
        if (!text.equals(before)) {
            write(text);
            LOGGER.info("[AddressBans] " + file + " put in order: " + (BanList.parse(before).size() - still.size())
                    + " ban(s) ended, " + still.size() + " still on, " + BanList.strange(text).size() + " line(s) not an address");
        }
        on = still;
        strange = BanList.strange(text);
        BannedAddresses.changed();
        List<String> addresses = still.stream().map(BanList.Ban::address).toList();
        String rules = still.isEmpty() ? "" : rules(addresses, LoginGuard.sshPortsLeftOpen());
        if (rules.equals(loaded) && (rules.isEmpty() || !now && inPf(addresses))) return;
        // Nobody banned and nothing of ours in pf, as on most servers: pf is not asked for an anchor it does not have.
        if (rules.isEmpty() && loaded == null && inPf(addresses)) {
            loaded = "";
            return;
        }
        String said = pf.apply(rules);
        if (said == null) loaded = rules;
        else if (loaded == null || !loaded.equals("not loaded: " + rules)) {
            loaded = "not loaded: " + rules;
            // INFO, not WARNING: pf off is a state of the machine, said by the page; an update of the panel goes back at
            // every warning of a start.
            LOGGER.info("[AddressBans] pf did not take the bans by hand, the panel refuses them all the same: " + said);
        }
    }

    /**
     * The anchor's rules: every address of the list out, whatever it asks for; with {@code open} ports (sshd's, when the
     * page's choice leaves them out) those stay as pf.conf says. No address, no rule. Pure.
     */
    static String rules(List<String> addresses, java.util.SortedSet<Integer> open) {
        if (addresses.isEmpty()) return "";
        return "table <" + TABLE + "> persist { " + String.join(", ", addresses) + " }\n" + String.join("\n", BanPorts.rules("block drop in quick", TABLE, open)) + "\n";
    }

    private static String load(String rules) {
        if (!Files.isExecutable(Path.of("/sbin/pfctl"))) return "no pfctl";
        if (!rules.isEmpty()) {
            Shell.Result r = Shell.runWithInput(Duration.ofSeconds(20), rules, "/sbin/pfctl", "-a", anchor, "-f", "-");
            return r.success() ? null : r.outputTrim();
        }
        // An empty text would leave pf's table there: the rules flushed, then the table. Two commands: of two -F in one,
        // pfctl does the last only (measured on FreeBSD 15.1).
        for (String what : List.of("rules", "Tables")) {
            Shell.Result r = Shell.run(Duration.ofSeconds(20), "/sbin/pfctl", "-a", anchor, "-F", what);
            if (!r.success()) return r.outputTrim();
        }
        return null;
    }

    /** pfctl with these arguments; a variable only for the tests. */
    static java.util.function.Function<String[], String> pfctl = arguments -> {
        String[] command = new String[arguments.length + 1];
        command[0] = "/sbin/pfctl";
        System.arraycopy(arguments, 0, command, 1, arguments.length);
        return Shell.run(Duration.ofSeconds(20), command).output();
    };

    /**
     * The connections it had open, which pf would let go on: ended. With SSH left as it is, sshd's stay: pfctl ends a
     * state by its number, and only the others' are given to it.
     */
    private static void closeConnections(String address, java.util.SortedSet<Integer> open) {
        if (held.get() == null) return;
        if (open.isEmpty()) pfctl.apply(new String[]{"-k", address});
        else for (String id : BanPorts.states(pfctl.apply(new String[]{"-ss", "-vv"}), BanList.covered(address), open))
            pfctl.apply(new String[]{"-k", "id", "-k", id});
    }

    private static ScheduledExecutorService scheduler;

    /** At the panel's start: the bans of the file in pf and in the panel, then a look every {@link #EVERY}. */
    public static synchronized void start() {
        if (scheduler != null) return;
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "bans-by-hand");
            t.setDaemon(true);
            return t;
        });
        look();
        scheduler.scheduleWithFixedDelay(AddressBans::look, EVERY.toSeconds(), EVERY.toSeconds(), TimeUnit.SECONDS);
    }

    private static String notRead = "";

    private static void look() {
        SiteBans.started = true;
        try {
            refresh(false);
            notRead = "";
        } catch (LinkTarget.Refused e) {
            if (!e.getMessage().equals(notRead)) LOGGER.info("[AddressBans] the bans stay as they were: " + e.getMessage());
            notRead = e.getMessage();
        } catch (Throwable e) {
            // Throwable: what leaves a periodic task stops all its later runs (PeriodicTasksTest). The bans of before stay.
            LOGGER.log(Level.WARNING, "[AddressBans] the bans by hand were not looked at: " + e.getClass().getSimpleName(), e);
        }
        // fail2ban's bans too, which only its own file says.
        SiteBans.follow();
    }
}
