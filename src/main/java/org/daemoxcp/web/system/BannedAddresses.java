package org.daemoxcp.web.system;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The addresses fail2ban blocks, refused by the panel itself too (26/11/2026).
 *
 * <p>fail2ban blocked them only in pf. When the panel's name goes through Cloudflare's proxy, the connection reaches
 * pf from one of Cloudflare's addresses, and the visitor's own address (the one in the sign-in log, from
 * CF-Connecting-IP) is never the one pf sees. Measured on the VM: after six failed sign-ins fail2ban banned the
 * address in pf, and the same visitor, through "Cloudflare", still got the panel's pages.
 *
 * <p>Now the jail has a second action ({@link Fail2ban#actionText}) that keeps the banned addresses in {@link #FILE},
 * and every request of the panel whose real address is in it is refused. fail2ban still decides: its jail's numbers,
 * {@code fail2ban-client ... unbanip} lifts both blocks. An IPv6 address counts for its whole /64: whoever has one
 * address has the /64, and takes a new one at every attempt.
 */
public final class BannedAddresses {

    /** Written by fail2ban's action, read here. Root only. */
    public static final String FILE = RcService.DATA_DIR + "/banned-addresses";

    // A variable only so that the tests can use a file of their own.
    static Path file = Path.of(FILE);

    private static final Object LOCK = new Object();
    private static volatile List<InetAddress> banned = List.of();
    /** The file's time and size when it was last read: a change within the same instant changes the size. */
    private static volatile String seen = null;
    private static volatile long checked = 0;

    private BannedAddresses() {}

    /** The addresses in the file's text: one per line, literal addresses only. Pure. */
    static List<InetAddress> parse(String text) {
        List<InetAddress> out = new ArrayList<>();
        if (text == null) return out;
        for (String line : text.split("\n")) {
            InetAddress a = TrustedProxy.address(line.trim());
            if (a != null) out.add(a);
        }
        return out;
    }

    /** True if the address is one of the list: IPv4 itself, IPv6 its /64. Pure. */
    static boolean covers(List<InetAddress> list, InetAddress a) {
        if (a == null) return false;
        byte[] b = a.getAddress();
        for (InetAddress x : list) {
            byte[] y = x.getAddress();
            if (y.length != b.length) continue;
            if (b.length == 4 ? Arrays.equals(b, y) : Arrays.equals(b, 0, 8, y, 0, 8)) return true;
        }
        return false;
    }

    /** True if fail2ban blocks this address (the request's real address, through Cloudflare too). */
    public static boolean isBanned(String ip) {
        InetAddress a = TrustedProxy.address(ip);
        if (a == null) return false;
        return covers(current(), a);
    }

    /**
     * The file's text as it is, for the web part (the root part's operation /op/banned); "" if there is none, null when
     * it could not be read. Until 18/12/2026 that was "" too, and the web part emptied its list: every address banned
     * let in, behind Cloudflare, until the file could be read again.
     */
    public static String fileText() {
        try {
            return Files.isRegularFile(file) ? Files.readString(file, StandardCharsets.UTF_8) : "";
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * The list's text from somewhere else than the file: the web part of the privilege separation asks the root part
     * (27/11/2026), whose file this is. Null: the file.
     */
    public static java.util.function.Supplier<String> remote = null;

    /** The first list was asked (answered or not): from then on it is asked beside the requests, never waited for. */
    private static volatile boolean remoteAsked = false;
    private static volatile boolean remoteRefreshing = false;

    /** The list from the root part; when it does not answer, the list as it was. */
    private static void loadRemote() {
        String text = remote.get();
        if (text != null) banned = List.copyOf(parse(text));
    }

    /**
     * The web part asks for the first list at its start, while the root part that started it answers: a request that
     * came later, with the root part stuck, would otherwise wait for the first list (measured on the VM, 27/11/2026).
     */
    public static void preload() {
        current();
    }

    /** The list, read again when the file changed; at most one look at the file every two seconds. */
    private static List<InetAddress> current() {
        long now = System.currentTimeMillis();
        if (now - checked < 2000) return banned;
        synchronized (LOCK) {
            if (now - checked < 2000) return banned;
            checked = now;
            if (remote != null) {
                // The first list is waited for, once (preload, at the web part's start); the next ones are asked beside
                // the requests, which keep the list as it was meanwhile, even when the first one got no answer: a root
                // part that is stuck never holds a request (27/11/2026).
                if (!remoteAsked) {
                    remoteAsked = true;
                    loadRemote();
                } else if (!remoteRefreshing) {
                    remoteRefreshing = true;
                    Thread.ofVirtual().name("banned-refresh").start(() -> {
                        try {
                            loadRemote();
                        } finally {
                            remoteRefreshing = false;
                        }
                    });
                }
                return banned;
            }
            try {
                if (!Files.isRegularFile(file)) {
                    banned = List.of();
                    seen = null;
                    return banned;
                }
                String t = Files.getLastModifiedTime(file) + "/" + Files.size(file);
                if (!t.equals(seen)) {
                    banned = List.copyOf(parse(Files.readString(file, StandardCharsets.UTF_8)));
                    seen = t;
                }
            } catch (IOException e) {
                // The list as it was: a file being rewritten is read at the next look.
            }
            return banned;
        }
    }

    /** For the tests: the next look reads the file again. */
    static void forget() {
        synchronized (LOCK) {
            checked = 0;
            seen = null;
            remoteAsked = false;
        }
    }
}
