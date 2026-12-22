package org.daemoxcp.web.util;

import java.net.Inet6Address;
import java.net.InetAddress;

/**
 * The host fields (the connectors' MySQL, MySQL's public address, the panel's address in the console) and the IPv6
 * addresses written in them (26/11/2026).
 *
 * <p>Before, every host field allowed letters, digits, dots and hyphens only: an IPv6 address was refused, or worse,
 * cleaned into another text without a word (MySQL's public address turned {@code 2001:db8::1} into
 * {@code 2001db81}). And where an address goes into a URL ({@code jdbc:mysql://}, {@code https://}) an IPv6 address
 * needs its brackets, or the colons are taken for the port.
 *
 * <p>Literals only: nothing here asks the DNS. An IPv6 address is kept in its short form (RFC 5952: lowercase, the
 * longest run of zeros as {@code ::}), so that two ways of writing the same address are the same text.
 */
public final class HostLiteral {

    private HostLiteral() {}

    /**
     * The IPv6 address written in {@code s}, bare or in brackets, in its short form; null if it is not one. No zone
     * ({@code %vtnet0}: an address valid on one link only is not a host for a field), no IPv4-mapped address
     * ({@code ::ffff:192.0.2.1}: that is an IPv4 address, written as one).
     */
    public static String ipv6(String s) {
        if (s == null) return null;
        String t = s.strip();
        if (t.startsWith("[") && t.endsWith("]")) t = t.substring(1, t.length() - 1);
        if (t.isEmpty() || t.length() > 45 || t.indexOf(':') < 0 || !t.matches("[0-9A-Fa-f:.]+")) return null;
        try {
            InetAddress a = Inet6Address.ofLiteral(t);
            return a instanceof Inet6Address ? shortForm(a.getAddress()) : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** The RFC 5952 form of 16 bytes: lowercase hex, no leading zeros, the longest run of two or more zero groups as {@code ::}. */
    public static String shortForm(byte[] b) {
        int[] g = new int[8];
        for (int i = 0; i < 8; i++) g[i] = ((b[2 * i] & 0xff) << 8) | (b[2 * i + 1] & 0xff);
        int bestStart = -1, bestLen = 0;
        for (int i = 0; i < 8; ) {
            if (g[i] != 0) { i++; continue; }
            int j = i;
            while (j < 8 && g[j] == 0) j++;
            if (j - i > bestLen) { bestStart = i; bestLen = j - i; }
            i = j;
        }
        if (bestLen < 2) bestStart = -1;
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < 8; i++) {
            if (i == bestStart) {
                out.append("::");
                i += bestLen - 1;
                continue;
            }
            if (out.length() > 0 && out.charAt(out.length() - 1) != ':') out.append(':');
            out.append(Integer.toHexString(g[i]));
        }
        return out.toString();
    }

    /** For a URL ({@code https://}, {@code jdbc:mysql://}): an IPv6 address in brackets, anything else as it is. */
    public static String forUrl(String host) {
        String v6 = ipv6(host);
        return v6 == null ? host : "[" + v6 + "]";
    }

    /**
     * A host field: a name (letters, digits, dots and hyphens, up to 253, as the fields allowed before; an IPv4 address
     * is written that way too) or an IPv6 address, bare or in brackets. The form to keep: the name as it is, the IPv6
     * address short and without brackets. Null when it is neither: refused, never cleaned (rule r4).
     */
    public static String field(String s) {
        if (s == null) return null;
        String v6 = ipv6(s);
        if (v6 != null) return v6;
        return s.matches("[A-Za-z0-9.-]{1,253}") ? s : null;
    }
}
