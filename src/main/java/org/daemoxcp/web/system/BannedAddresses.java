package org.daemoxcp.web.system;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.daemoxcp.web.security.BanList;
import org.daemoxcp.web.util.FileText;

/**
 * The addresses fail2ban bans, and the ones banned by hand (AddressBans), refused by the panel itself too (26/11/2026).
 *
 * <p>fail2ban blocked them only in pf. When the panel's name goes through Cloudflare's proxy, the connection reaches
 * pf from one of Cloudflare's addresses, and the visitor's own address (the one in the sign-in log, from
 * CF-Connecting-IP) is never the one pf sees. Measured on the VM: after six failed sign-ins fail2ban banned the
 * address in pf, and the same visitor, through "Cloudflare", still got the panel's pages.
 *
 * <p>Now the jail has a second action ({@link Fail2ban#actionText}) that keeps the banned addresses in {@link #FILE},
 * and every request of the panel whose real address is in it is refused. fail2ban still decides: its jail's numbers,
 * {@code fail2ban-client unban <address>} lifts both blocks. Since 28/12/2026 the bans by hand are in the list too. An IPv6 address counts for its whole /64: whoever has one
 * address has the /64, and takes a new one at every attempt.
 */
public final class BannedAddresses {

    /** Written by fail2ban's action, read here. Root only. */
    public static final String FILE = RcService.DATA_DIR + "/banned-addresses";

    // A variable only so that the tests can use a file of their own.
    static Path file = Path.of(FILE);

    private static final Object LOCK = new Object();
    private static volatile List<Entry> banned = List.of();
    private static volatile long checked = 0;

    private BannedAddresses() {}

    /** One line of the list: the address as it is written there, what it covers, and whether an administrator banned it. */
    public record Entry(String address, BanList.Network network, boolean byHand) {}

    /** What follows an address banned by hand, in the text the root part gives the web part. */
    private static final String BY_HAND = " # by hand";

    /** The addresses in the list's text: one per line, literal addresses only. Pure. */
    static List<Entry> parse(String text) {
        List<Entry> out = new ArrayList<>();
        if (text == null) return out;
        for (String line : text.split("\n")) {
            boolean byHand = line.endsWith(BY_HAND);
            String address = (byHand ? line.substring(0, line.length() - BY_HAND.length()) : line).strip();
            BanList.Network n = BanList.covered(address);
            if (n != null) out.add(new Entry(address, n, byHand));
        }
        return out;
    }

    /** The line that covers the address, null without one: IPv4 itself, IPv6 its /64, a network the ones in it. Pure. */
    static Entry covering(List<Entry> list, InetAddress a) {
        if (a == null) return null;
        for (Entry e : list) if (e.network().covers(a)) return e;
        return null;
    }

    /** What bans this address (the request's real address, through Cloudflare too), null when nothing does. */
    public static Entry of(String ip) {
        InetAddress a = TrustedProxy.address(ip);
        return a == null ? null : covering(current(), a);
    }

    public static boolean isBanned(String ip) {
        return of(ip) != null;
    }

    /**
     * The list's text, for this part of the panel and for the web part (the root part's operation /op/banned): fail2ban's
     * file, then the bans by hand; "" if there is none, null when the file could not be read. Until 18/12/2026 that was ""
     * too, and the web part emptied its list: every address banned let in, behind Cloudflare, until it could be read again.
     */
    public static String fileText() {
        try {
            StringBuilder out = new StringBuilder(Files.isRegularFile(file) ? FileText.read(file) : "");
            List<BanList.Ban> hand = AddressBans.list();
            if (!hand.isEmpty() && !out.isEmpty() && out.charAt(out.length() - 1) != '\n') out.append('\n');
            for (BanList.Ban b : hand) out.append(b.address()).append(BY_HAND).append('\n');
            return out.toString();
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * The list's text from somewhere else than the file: the web part of the privilege separation asks the root part
     * (27/11/2026), whose file this is. Null: the file.
     */
    public static java.util.function.Supplier<String> remote = null;

    /** The first list was asked (answered or not): from then on it is asked beside the requests, never waited for long. */
    private static volatile boolean remoteAsked = false;
    private static volatile boolean remoteRefreshing = false;
    /** How long a request waits for the list it has just asked for (28/12/2026). */
    static final java.time.Duration PATIENCE = java.time.Duration.ofMillis(300);
    /** The last list asked for was late, or did not come: until one comes no request waits. */
    private static volatile boolean late = false;

    /** The list from the root part; when it does not answer, the list as it was. */
    private static void loadRemote() {
        String text = remote.get();
        if (text != null) banned = List.copyOf(parse(text));
        late = text == null;
    }

    /**
     * The web part asks for the first list at its start, while the root part that started it answers: a request that
     * came later, with the root part stuck, would otherwise wait for the first list (measured on the VM, 27/11/2026).
     */
    public static void preload() {
        current();
    }

    /** The list; read again at most every two seconds, or at once after a ban by hand changed here. */
    private static List<Entry> current() {
        long now = System.currentTimeMillis();
        if (now - checked < 2000) return banned;
        synchronized (LOCK) {
            if (now - checked < 2000) return banned;
            checked = now;
            if (remote != null) {
                // The first list is waited for, once (preload, at the web part's start). The next ones are asked beside
                // the request that found the list old, which waits a moment for the answer: until 28/12/2026 it did not,
                // and the first request after a ban, or after its end, was judged by the list of before. Once an answer
                // was late nobody waits any more, until one comes: a root part that is stuck never holds the requests
                // (27/11/2026).
                if (!remoteAsked) {
                    remoteAsked = true;
                    loadRemote();
                } else if (!remoteRefreshing) {
                    remoteRefreshing = true;
                    Thread asking = Thread.ofVirtual().name("banned-refresh").start(() -> {
                        try {
                            loadRemote();
                        } finally {
                            remoteRefreshing = false;
                        }
                    });
                    try {
                        if (!late && !asking.join(PATIENCE)) late = true;
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return banned;
            }
            // The list as it was when the file could not be read: one being written is read at the next look.
            String text = fileText();
            if (text != null) banned = List.copyOf(parse(text));
            return banned;
        }
    }

    /**
     * The bans changed: the next request reads the list again. Called where they change, and in the web part once the
     * root part has answered an action of the system pages: the list it has was read as that request came in.
     */
    public static void changed() {
        checked = 0;
    }

    /** For the tests: as at the start. */
    static void forget() {
        synchronized (LOCK) {
            checked = 0;
            remoteAsked = false;
            late = false;
        }
    }
}
