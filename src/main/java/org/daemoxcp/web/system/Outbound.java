package org.daemoxcp.web.system;

import org.daemoxcp.web.util.Shell;

import java.time.Duration;

/**
 * Which family Java tries first when a name has both IPv4 and IPv6 addresses (26/11/2026).
 *
 * <p>Java tries the first address a name resolves to, and only that one, and by default the IPv4 addresses come
 * first. Measured on the VM with its IPv4 default route removed (an IPv6-only server, the cheaper kind some providers
 * sell): the DNS answered, IPv6 worked, and Java's request to api.cloudflare.com failed at once with "Network is
 * unreachable". Every request of the panel's own (Cloudflare's API, Cloudflare's address lists) went that way.
 * {@code fetch} and {@code pkg} were not affected: they try the next address.
 *
 * <p>So, at the start, before anything opens a connection: with no IPv4 default route and an IPv6 one, Java tries
 * IPv6 first ({@code java.net.preferIPv6Addresses=true}, measured: the same request answered 200). A server with
 * IPv4 keeps Java's own order, the one it had before, so nothing changes on it. Java reads the property once, the
 * first time it resolves a name: that is why this runs first in Main, and why a change of routes is seen at the next
 * start of the panel.
 *
 * <p>GitHub has no IPv6 address at all (measured 26/11/2026: github.com, api.github.com and the release downloads
 * have no AAAA record): on an IPv6-only server the release check says so (ReleaseCheck, "no_ipv4").
 */
public final class Outbound {

    static final String PROPERTY = "java.net.preferIPv6Addresses";

    /**
     * The choice of the root part, on the web part's command line (PanelSeparation.command), with the property itself
     * when it is on: the web part runs no command (Shell), so it does not ask route again (stage 5, 27/11/2026).
     */
    static final String FROM_ROOT_PART = "daemoxcp.web.outbound";

    static final java.util.Set<String> CHOICES = java.util.Set.of("ipv6-first", "default", "set-by-hand");

    /** What was chosen at this start, for the log and the diagnosis: "ipv6-first", "default", or "set-by-hand". */
    private static volatile String chosen = "default";

    private Outbound() {}

    /** True when the server has no IPv4 default route and has an IPv6 one. Pure. */
    static boolean ipv6First(boolean ipv4Route, boolean ipv6Route) {
        return !ipv4Route && ipv6Route;
    }

    /** {@code route -n get} answers with exit 0 and an "interface:" line when the family has a default route. Pure. */
    static boolean hasRoute(int exitCode, String output) {
        return exitCode == 0 && output != null && output.contains("interface:");
    }

    /** At the start, before any name is resolved. A value given on the command line is left as it is. */
    public static void choose() {
        try {
            String fromRoot = System.getProperty(FROM_ROOT_PART);
            if (fromRoot != null) {
                chosen = CHOICES.contains(fromRoot) ? fromRoot : "default";
                return;
            }
            if (System.getProperty(PROPERTY) != null) {
                chosen = "set-by-hand";
                return;
            }
            if (!System.getProperty("os.name", "").toLowerCase().contains("freebsd")) return;
            Shell.Result v4 = Shell.run(Duration.ofSeconds(5), "/sbin/route", "-n", "get", "-inet", "default");
            Shell.Result v6 = Shell.run(Duration.ofSeconds(5), "/sbin/route", "-n", "get", "-inet6", "default");
            if (ipv6First(hasRoute(v4.exitCode(), v4.output()), hasRoute(v6.exitCode(), v6.output()))) {
                System.setProperty(PROPERTY, "true");
                chosen = "ipv6-first";
            }
        } catch (Exception e) {
            // Java's own order: the one it always had
        }
    }

    /** What was chosen at this start. */
    public static String chosen() {
        return chosen;
    }

    /**
     * The arguments that hand this process's choice to the web part: the choice, and Java's property when it is set
     * here (chosen at this start or by hand), with its value.
     */
    public static java.util.List<String> forWebPart() {
        java.util.List<String> out = new java.util.ArrayList<>();
        String value = System.getProperty(PROPERTY);
        if (value != null && value.matches("true|false")) out.add("-D" + PROPERTY + "=" + value);
        out.add("-D" + FROM_ROOT_PART + "=" + chosen);
        return out;
    }
}
