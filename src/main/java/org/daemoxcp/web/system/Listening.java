package org.daemoxcp.web.system;

import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Who listens on a TCP port, and on which address family (26/11/2026).
 *
 * <p>The diagnosis said "443 listening" when any line of sockstat had ":443": with nginx on IPv4 only (every virtual
 * host had "listen 443 ssl;" and nothing for IPv6) it said yes, while a visitor or Cloudflare reaching the site over
 * IPv6 got "connection refused" (Cloudflare's error 521). Here the family is read from sockstat's PROTO column: tcp4,
 * tcp6, or tcp46 for a socket that takes both.
 */
public final class Listening {

    private Listening() {}

    /**
     * The families ("4", "6") that listen on the port, from the output of {@code sockstat -l -4 -6 -P tcp}. Pure.
     * A line is USER COMMAND PID FD PROTO LOCAL FOREIGN; LOCAL ends with ":port".
     */
    static Set<String> families(String sockstat, int port) {
        Set<String> out = new LinkedHashSet<>();
        if (sockstat == null) return out;
        for (String line : sockstat.split("\n")) {
            String[] f = line.trim().split("\\s+");
            if (f.length < 6) continue;
            String proto = f[4], local = f[5];
            if (!local.endsWith(":" + port)) continue;
            if (proto.equals("tcp4") || proto.equals("tcp46")) out.add("4");
            if (proto.equals("tcp6") || proto.equals("tcp46")) out.add("6");
        }
        return out;
    }

    /** The families listening on the port now. */
    public static Set<String> families(int port) {
        return families(org.daemoxcp.web.util.Shell.run(Duration.ofSeconds(10), "/usr/bin/sockstat", "-l", "-4", "-6", "-P", "tcp").output(), port);
    }
}
