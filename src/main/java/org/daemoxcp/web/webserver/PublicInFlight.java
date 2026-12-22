package org.daemoxcp.web.webserver;

import java.util.HashMap;
import java.util.Map;

/**
 * How many requests may be in flight at once on the public routes the web part forwards to the root part (the sign-in,
 * the logout, the language), which anyone may send without a session: per client (an IPv4 address, the /64 of an IPv6
 * one, as LoginCodes counts them) and in all. Over a limit the request is answered at once with 503, before its body
 * is read. Security review 01/12/2026, F57: before there was no limit, and with 16 MB per body a few dozen parallel
 * requests filled the memory of both parts.
 *
 * A signed-in administrator's requests do not count here: they reach the root part only with a session it confirmed.
 */
public final class PublicInFlight {
    /** At once from one client: a browser signing in sends one or two. */
    public static volatile int perClient = 8;
    /** At once from everyone. */
    public static volatile int total = 64;

    private static final Map<String, Integer> BY_CLIENT = new HashMap<>();
    private static int all;
    private static long refusedSinceNote;
    private static long lastNote;

    private PublicInFlight() {}

    /** True if this client's request may go on (then leave() once it is answered); false if a limit is reached. */
    public static synchronized boolean enter(String client) {
        int mine = BY_CLIENT.getOrDefault(client, 0);
        if (mine >= perClient || all >= total) {
            refusedSinceNote++;
            return false;
        }
        BY_CLIENT.put(client, mine + 1);
        all++;
        return true;
    }

    /** The request of this client has been answered. */
    public static synchronized void leave(String client) {
        Integer mine = BY_CLIENT.get(client);
        if (mine == null) return;
        if (mine <= 1) BY_CLIENT.remove(client);
        else BY_CLIENT.put(client, mine - 1);
        all--;
    }

    /** The requests in flight now, from everyone. */
    public static synchronized int inFlight() { return all; }

    /**
     * How many requests were refused since the last time this said it, at most once a minute (-1 the other times): a
     * flood of requests does not become a flood of log lines.
     */
    static synchronized long refusedToLog(long now) {
        if (refusedSinceNote == 0 || now - lastNote < 60_000L) return -1;
        long n = refusedSinceNote;
        refusedSinceNote = 0;
        lastNote = now;
        return n;
    }
}
