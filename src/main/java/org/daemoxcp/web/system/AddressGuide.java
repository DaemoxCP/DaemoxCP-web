package org.daemoxcp.web.system;

import java.util.ArrayList;
import java.util.List;

/**
 * The address guide: from the server's state and the goal (IPv4 and IPv6, IPv4 only, IPv6 only) the steps, in order,
 * each "done", "now", "next" or "blocked" with the reason. The page shows the current step with one button; the steps
 * the administrator does outside the panel (the provider's firewall, the DNS records, the IPv4 that only the provider
 * removes) are confirmed by them, or checked again. Ported from DaemoxCP Mail on 26/11/2026, without the mail's steps
 * (reverse DNS, the mail name's records).
 *
 * <p>Logic only, no commands: the facts are gathered by the caller (ServerAddresses, IpFamily), so every combination
 * can be tested without a network.
 *
 * <p>The order, chosen so as not to lock anyone out:
 * <ul>
 *   <li>towards IPv4 and IPv6: each family complete (an address that goes out to the internet; for IPv6, the provider's
 *       firewall letting it in, which the server cannot see), then pf letting both in;</li>
 *   <li>towards IPv4 only: pf refusing IPv6 first (a refusal at once: browsers move to IPv4 without waiting), then the
 *       AAAA records that point here removed, then the IPv6 address. Not from a browser that comes in over IPv6.</li>
 *   <li>towards IPv6 only: IPv6 complete, the names on IPv6 (an AAAA and no A: with an A record Cloudflare's proxy
 *       goes over IPv4), pf refusing IPv4, which can still be undone, then the IPv4 that the provider removes and its
 *       leftover configuration. pf only from a browser that comes in over IPv6; removing IPv4 only when SSH listens on
 *       IPv6 too, since afterwards that is the only way in.</li>
 * </ul>
 */
public final class AddressGuide {

    public enum Goal {
        BOTH("both"), V4("ipv4"), V6("ipv6");
        public final String key;
        Goal(String key) { this.key = key; }
        public static Goal of(String k) {
            for (Goal g : values()) if (g.key.equals(k)) return g;
            return null;
        }
    }

    /**
     * What is known about the server. namesConfirmed: the goal for which the administrator confirmed the DNS records
     * ("ipv4" or "ipv6"), or empty.
     */
    public record Facts(boolean v4, boolean v4Internet, boolean v4Config,
                        boolean v6, boolean v6Internet, boolean v6Firewall, String namesConfirmed,
                        IpFamily.Family family, IpFamily.Family via, boolean sshOnV6) {}

    /** A step: id (which is also the text key), who does it ("panel" or "you"), state, reason if blocked. */
    public record Step(String id, String who, String status, String blocked) {}

    private AddressGuide() {}

    public static List<Step> plan(Facts f, Goal g) {
        List<String> ids = switch (g) {
            case BOTH -> List.of("v4Address", "v6Address", "v6Firewall", "familyBoth");
            case V4 -> List.of("v4Address", "familyV4", "namesV4", "v6AddressRemove");
            case V6 -> List.of("v6Address", "v6Firewall", "namesV6", "familyV6", "v4Provider", "v4Clean");
        };
        List<Step> out = new ArrayList<>();
        boolean nowGiven = false;
        for (String id : ids) {
            if (done(f, id, g)) {
                out.add(new Step(id, who(id), "done", null));
                continue;
            }
            if (nowGiven) {
                out.add(new Step(id, who(id), "next", null));
                continue;
            }
            nowGiven = true;
            String why = blocked(f, id);
            out.add(new Step(id, who(id), why == null ? "now" : "blocked", why));
        }
        return out;
    }

    /** Whether the server's state already matches the goal (all steps done). */
    public static boolean reached(List<Step> plan) {
        for (Step s : plan) if (!"done".equals(s.status())) return false;
        return true;
    }

    static String who(String id) {
        return switch (id) {
            case "v6Firewall", "namesV4", "namesV6", "v4Provider" -> "you";
            default -> "panel";
        };
    }

    static boolean done(Facts f, String id, Goal g) {
        return switch (id) {
            case "v4Address" -> f.v4() && f.v4Internet();
            case "v6Address" -> f.v6() && f.v6Internet();
            // The server cannot see the provider's firewall from inside: the administrator confirms it, after looking.
            case "v6Firewall" -> f.v6Firewall();
            case "namesV4", "namesV6" -> g.key.equals(f.namesConfirmed());
            case "familyBoth" -> f.family() == IpFamily.Family.BOTH;
            case "familyV4" -> f.family() == IpFamily.Family.IPV4;
            case "familyV6" -> f.family() == IpFamily.Family.IPV6;
            case "v6AddressRemove" -> !f.v6();
            case "v4Provider" -> !f.v4Internet();
            case "v4Clean" -> !f.v4() && !f.v4Config();
            default -> false;
        };
    }

    /** Why the current step cannot be done yet (a language key), or null. */
    static String blocked(Facts f, String id) {
        return switch (id) {
            // The family the administrator is using the panel from is not closed from the panel: from the terminal it
            // can (--ip-family), and it can always be undone there.
            case "familyV4", "v6AddressRemove" -> f.via() == IpFamily.Family.IPV6 ? "guide.blocked.viaV6" : null;
            case "familyV6" -> f.via() == IpFamily.Family.IPV4 ? "guide.blocked.viaV4" : null;
            case "v4Provider" -> f.via() != IpFamily.Family.IPV6 ? "guide.blocked.viaV4"
                    : !f.sshOnV6() ? "guide.blocked.sshV4" : null;
            case "v4Clean" -> f.v4Internet() ? "guide.blocked.v4Works" : null;
            default -> null;
        };
    }
}
