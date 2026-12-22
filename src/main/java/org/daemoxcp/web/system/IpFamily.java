package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.util.Shell;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * The address family the sites, the panel and a MySQL open to other machines accept: IPv4 and IPv6 together, IPv4
 * only or IPv6 only, chosen on the Settings page (26/11/2026, from DaemoxCP Mail's IpFamily without the mail's parts).
 *
 * <p>The services always listen on both families: nginx has {@code listen [::]:443} next to {@code listen 443}
 * (VhostIpv6), the panel's Java socket takes both, MySQL listens on {@code *} when it is open to others. Only pf
 * decides (PfPolicy): the services' rule gets the family, and the other family gets a refusal at once (block return),
 * so a browser that tries it moves to the other without waiting. Changing the choice rewrites pf and nothing else: no
 * service is restarted. SSH never follows the choice: its rule stays without a family, sshd is not touched. The
 * loopback is not filtered, so the services keep talking to each other on 127.0.0.1 and ::1.
 *
 * <p>Until the administrator chooses, pf is as before: both families.
 */
public final class IpFamily {

    private static final Logger LOGGER = Logger.getLogger(IpFamily.class.getName());

    /** The choice, in the panel's settings: "both", "ipv4" or "ipv6". Without a value, no choice (both). */
    public static final String SETTING = "ip_family";

    public enum Family {
        BOTH("both", ""), IPV4("ipv4", "inet "), IPV6("ipv6", "inet6 ");

        /** The saved value. */
        public final String key;
        /** The pf word before "proto", with its space; empty for both. */
        public final String pf;

        Family(String key, String pf) {
            this.key = key;
            this.pf = pf;
        }

        public boolean v4() { return this != IPV6; }

        public boolean v6() { return this != IPV4; }

        /** The family of that saved value, or null. */
        public static Family of(String key) {
            if (key == null) return null;
            for (Family f : values()) if (f.key.equals(key.trim().toLowerCase(Locale.ROOT))) return f;
            return null;
        }
    }

    /** What the server has in each family: an address that is not link-local, and a default route. */
    public record Network(boolean v4, boolean v6) {}

    /** The server's network now; another one in the tests. */
    static Supplier<Network> network = IpFamily::networkNow;
    /** pf written again with the choice (PfPolicy.ensure); a counter in the tests. */
    static Runnable pf = org.daemoxcp.web.security.PfPolicy::ensure;
    /** pf's rules in the kernel (pfctl -sr); a text in the tests. */
    static Supplier<String> rules = () -> Shell.run(Duration.ofSeconds(15), "/sbin/pfctl", "-sr").output();
    /** Whether the panel's name goes through Cloudflare's proxy (true, false, or null when unknown). */
    static Supplier<Boolean> panelViaCloudflare = IpFamily::panelViaCloudflareNow;

    private IpFamily() {}

    // ===================== the choice =====================

    /** The administrator's choice, or null if they never chose (or the database does not answer). */
    public static Family chosen() {
        try {
            return org.daemoxcp.web.Main.dbManager == null ? null : Family.of(org.daemoxcp.web.Main.dbManager.setting(SETTING, ""));
        } catch (Exception e) {
            return null;
        }
    }

    /** The one in use: the choice, or both. */
    public static Family effective() {
        Family c = chosen();
        return c == null ? Family.BOTH : c;
    }

    /** The pf word for the services' rule: empty without a choice (as before). */
    public static String pfKeyword() {
        Family c = chosen();
        return c == null ? "" : c.pf;
    }

    /** The outcome of a choice: done, to be confirmed (with the warnings), or refused (with the reason). */
    public record Outcome(boolean done, boolean confirm, List<String> warnings, String error) {
        static Outcome ok(List<String> w) { return new Outcome(true, false, w, null); }
        static Outcome ask(List<String> w) { return new Outcome(false, true, w, null); }
        static Outcome no(String why) { return new Outcome(false, false, List.of(), why); }
    }

    /**
     * The administrator's choice. The server must have an address and a route in the family that stays; then the
     * warnings, which ask for a confirmation; then pf with the new choice, checked in the kernel. If pf does not show
     * it (a pf.conf with rules of someone else's, which the panel leaves alone), the previous choice comes back.
     * {@code via} is the address of whoever chooses, as the panel sees it (behind Cloudflare the browser's, rule r18),
     * null from the terminal.
     */
    public static synchronized Outcome choose(Family f, boolean confirmed, String via) {
        if (org.daemoxcp.web.Main.dbManager == null) return Outcome.no(I18n.tr("server.ipf.noDatabase"));
        if (f == null) return Outcome.no(I18n.tr("server.ipf.badChoice"));
        String missing = missingNetwork(f, network.get());
        if (missing != null) return Outcome.no(I18n.tr(missing));
        List<String> warnings = warnings(f, connectionFamily(via), panelViaCloudflare.get());
        if (!confirmed && !warnings.isEmpty()) return Outcome.ask(warnings);

        String before = org.daemoxcp.web.Main.dbManager.setting(SETTING, "");
        if (!org.daemoxcp.web.Main.dbManager.saveSetting(SETTING, f.key)) return Outcome.no(I18n.tr("server.ipf.notSaved"));
        pf.run();
        if (!inKernel(f, rules.get())) {
            org.daemoxcp.web.Main.dbManager.saveSetting(SETTING, before == null ? "" : before);
            pf.run();
            LOGGER.warning("[IpFamily] pf does not show the choice " + f.key + ": the previous one is back");
            return Outcome.no(I18n.tr("server.ipf.notApplied"));
        }
        LOGGER.info("[IpFamily] DONE: the sites and the panel accept " + f.key + " (pf; the services listen on both, SSH untouched)");
        return Outcome.ok(warnings);
    }

    /**
     * Whether pf's rules in the kernel show the choice: with one family, the refusal of the other one; with both, no
     * refusal of either. Pure.
     */
    static boolean inKernel(Family f, String rules) {
        String r = rules == null ? "" : rules;
        boolean refuses4 = r.contains("block return in inet proto tcp"), refuses6 = r.contains("block return in inet6 proto tcp");
        return switch (f) {
            case BOTH -> !refuses4 && !refuses6;
            case IPV4 -> refuses6 && !refuses4;
            case IPV6 -> refuses4 && !refuses6;
        };
    }

    /** The reason (a language key) why the family cannot be chosen with this network, or null. Pure. */
    static String missingNetwork(Family f, Network n) {
        if (n == null) return "server.ipf.noNetwork";
        if (f == Family.IPV4 && !n.v4()) return "server.ipf.noIpv4";
        if (f == Family.IPV6 && !n.v6()) return "server.ipf.noIpv6";
        if (f == Family.BOTH && !n.v4() && !n.v6()) return "server.ipf.noNetwork";
        return null;
    }

    /** What whoever chooses must know first, as texts. Pure, apart from the texts. */
    static List<String> warnings(Family f, Family reachedBy, Boolean viaCloudflare) {
        List<String> w = new ArrayList<>();
        if (reachedBy == Family.IPV4 && !f.v4()) w.add(I18n.tr("server.ipf.warnYouV4"));
        if (reachedBy == Family.IPV6 && !f.v6()) w.add(I18n.tr("server.ipf.warnYouV6"));
        if (f == Family.IPV6) {
            w.add(I18n.tr("server.ipf.warnV6Only"));
            // Cloudflare reaches the server over IPv4 when a proxied name has an A record ("Cloudflare will prefer the
            // IPv4 address", developers.cloudflare.com/network/ipv6-compatibility/): with IPv4 refused, error 521.
            w.add(I18n.tr("server.ipf.warnCloudflare"));
        }
        if (f == Family.IPV4) w.add(I18n.tr("server.ipf.warnV4Only"));
        if (Boolean.TRUE.equals(viaCloudflare) && f != Family.BOTH) w.add(I18n.tr("server.ipf.warnPanelCloudflare"));
        return w;
    }

    /**
     * The family of a connection, from its address: IPV4 or IPV6, null for the loopback (an SSH tunnel, which pf does
     * not filter) or when unknown. An IPv4 address seen from an IPv6 socket (::ffff:a.b.c.d) is IPv4.
     */
    public static Family connectionFamily(String address) {
        if (address == null || address.isBlank()) return null;
        try {
            InetAddress a = InetAddress.ofLiteral(address.trim().replaceFirst("%.*$", ""));
            if (a.isLoopbackAddress() || a.isAnyLocalAddress()) return null;
            return a instanceof Inet4Address ? Family.IPV4 : Family.IPV6;
        } catch (Exception e) {
            return null;
        }
    }

    static Network networkNow() {
        ServerAddresses.State s = ServerAddresses.read();
        // Any IPv6 address that is not link-local counts here (a provider's or a local one): the family is about what
        // reaches the server, the guide about the internet.
        boolean v6 = s.v6().route() && !ServerAddresses.addressesAnyScope(s.iface()).isEmpty();
        return new Network(s.v4().present(), v6);
    }

    static Boolean panelViaCloudflareNow() {
        try {
            return CloudflareRanges.throughCloudflare(org.daemoxcp.web.security.PfPolicy.panelName());
        } catch (Exception e) {
            return null;
        }
    }
}
