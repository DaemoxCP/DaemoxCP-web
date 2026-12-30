package org.daemoxcp.web.webserver;

import com.sun.net.httpserver.HttpExchange;
import java.util.List;

/**
 * The Host header of a request: the panel answers only for its own name or one of this machine's addresses.
 *
 * <p>Split out of {@link SSLWebServer} (CLASS-SPLIT.md, stage 3).
 */
public final class HostCheck {

    private static final java.util.logging.Logger LOGGER = java.util.logging.Logger.getLogger(HostCheck.class.getName());

    private HostCheck() {}


    /**
     * The names that mean "listen on every address", not "the panel is called this".
     *
     * <p>Whoever writes {@code 0.0.0.0} in the address field is saying where to listen from,
     * not by which name it is reached: no browser will ever send {@code Host: 0.0.0.0}.
     */
    private static final java.util.Set<String> WILDCARD_HOSTS =
            java.util.Set.of("", "0.0.0.0", "::", "[::]", "*", "0:0:0:0:0:0:0:0");

    /** The addresses of this machine, reread every minute: interfaces change rarely. */
    private static volatile java.util.Set<String> localAddresses = java.util.Set.of();
    private static volatile long localAddressesRead = 0;

    public static boolean isWildcardHost(String configuredHost) {
        return configuredHost == null || WILDCARD_HOSTS.contains(configuredHost.trim().toLowerCase());
    }

    public static java.util.Set<String> localAddresses() {
        long now = System.currentTimeMillis();
        if (now - localAddressesRead < 60_000 && !localAddresses.isEmpty()) return localAddresses;
        java.util.Set<String> found = new java.util.HashSet<>();
        // The loopback is there anyway: if reading the interfaces failed, an empty set
        // would mean rejecting 127.0.0.1 too, that is locking out even whoever is on the
        // machine. A read error must not shut down the panel.
        found.add("127.0.0.1");
        found.add("0:0:0:0:0:0:0:1");
        try {
            for (java.net.NetworkInterface ni : java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces()))
                for (java.net.InetAddress a : java.util.Collections.list(ni.getInetAddresses()))
                    found.add(a.getHostAddress().replaceAll("%.*$", "").toLowerCase());
        } catch (Exception e) {
            LOGGER.warning("cannot read this machine's addresses: " + e.getMessage());
        }
        localAddresses = found;
        localAddressesRead = now;
        return found;
    }

    /**
     * The normal form of an IP address written out in full, or null if it is not an
     * address but a name.
     *
     * <p>It is needed because the same IPv6 address can be written in several ways:
     * {@code ::1} and {@code 0:0:0:0:0:0:0:1} are the same address, and comparing them as
     * text makes them come out different. Passing both through here makes them the same string.
     *
     * <p><strong>Nothing is ever resolved with DNS.</strong> Calling
     * {@code InetAddress.getByName} on a real name would mean querying DNS at every
     * request, and above all that any name pointed at this machine would
     * pass the check: that is exactly the rebinding the check defends against. A
     * name is recognized beforehand, from the text: a colon means IPv6, four groups of
     * digits separated by dots mean IPv4, everything else is a name.
     */
    static String literalIp(String name) {
        if (name == null || name.isEmpty()) return null;
        boolean v6 = name.indexOf(':') >= 0;
        if (!v6 && !name.matches("\\d{1,3}(\\.\\d{1,3}){3}")) return null;
        try {
            return java.net.InetAddress.getByName(name).getHostAddress()
                    .replaceAll("%.*$", "").toLowerCase();
        } catch (Exception e) {
            return null;
        }
    }

    /** The name inside a Host header, without the port, lowercase and without the trailing dot. */
    public static String hostName(String header) {
        if (header == null) return "";
        String h = header.trim();
        if (h.startsWith("[")) {                       // IPv6 in brackets: [::1] or [::1]:2096
            int close = h.indexOf(']');
            if (close > 0) return h.substring(1, close).toLowerCase();
        }
        int colon = h.indexOf(':');
        // A bare IPv6 has more than one ':' and is not split: the port, if any, comes
        // after the last ']', which is not there here.
        if (colon >= 0 && h.indexOf(':', colon + 1) < 0) h = h.substring(0, colon);
        if (h.endsWith(".")) h = h.substring(0, h.length() - 1);   // the dot of the DNS root
        return h.toLowerCase();
    }

    /**
     * Is the Host of the request the one through which this panel is reached?
     *
     * <p>The comparison is <strong>exact</strong> on the name. Before, it was enough for the Host
     * to <em>contain</em> the configured name, and containment is not identity: with
     * {@code panel.esempio.it} configured, {@code panel.esempio.it.qualcunaltro.com} passed
     * too, that is a name anyone can register. That check is not a detail of
     * courtesy: rpId and origin of the passkeys come from Host (see PasskeyService), and the
     * port is left out of the comparison because in front of the panel there may be a proxy
     * answering on 443.
     *
     * <p>A separate case: the configured address is a <em>wildcard</em> ({@code 0.0.0.0}). Then
     * it is not a name and cannot be one: no browser sends {@code Host: 0.0.0.0}, and indeed
     * every request was rejected with a DEBUG line and nothing else — panel on, port
     * open, no page. Measured: with {@code panel_ip = 0.0.0.0} the panel did not
     * serve anything, not even from 127.0.0.1. Here what "listen everywhere" can really
     * mean is accepted: {@code localhost}, or an IP address <em>of this machine</em>. Not
     * a name, because any name is exactly the rebinding this check defends
     * against. To use a name you configure it, and the startup says so.
     */
    static boolean hostAllowed(String hostHeader, String configuredHost) {
        String name = hostName(hostHeader);
        if (name.isEmpty()) return false;
        if (!isWildcardHost(configuredHost)) {
            String configured = hostName(configuredHost);
            // Two IP addresses are compared as addresses, not as text; two names as
            // text. This way the panel configured at ::1 also answers to 0:0:0:0:0:0:0:1.
            String a = literalIp(name), b = literalIp(configured);
            return a != null && b != null ? a.equals(b) : name.equals(configured);
        }
        if (name.equals("localhost")) return true;
        String ip = literalIp(name);
        return ip != null && localAddresses().contains(ip);
    }

    /**
     * The answer to a request for another name: 421, and what to do for who owns the server, in plain text. Until
     * 23/12/2026 the connection was closed with no answer: through Cloudflare whoever had skipped the panel's name in the
     * menu saw Cloudflare's error 520, which says nothing of it. It does not say which name is the right one.
     */
    public static void refuse(HttpExchange exchange) throws java.io.IOException {
        byte[] body = MISDIRECTED.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        Responses.addSecurityHeaders(exchange);
        exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=UTF-8");
        boolean head = "HEAD".equals(exchange.getRequestMethod());
        exchange.sendResponseHeaders(421, head ? -1 : body.length);
        if (!head) try (java.io.OutputStream os = exchange.getResponseBody()) { os.write(body); }
        exchange.close();
    }

    /**
     * What {@link #refuse} says: in English, before any language is known, the same in both panels. It does not say
     * what program answers; the guide has this sentence in its table of what can go wrong.
     */
    public static final String MISDIRECTED = "Misdirected request: this server does not answer to this name.\n";

    public static boolean check_host(HttpExchange exchange) {
        // A request the web part forwarded: it compared the Host with the panel's names itself, with the Cloudflare
        // address it saw (here the address is the client's). The root part trusts that check, as Mail's does.
        if (exchange instanceof ForwardedExchange) return true;
        try {
            List<String> hostHeaders = exchange.getRequestHeaders().get("Host");
            if (hostHeaders == null || hostHeaders.isEmpty()) {
                // INFO, as the refusal below: what a request did, not what is wrong with the panel. The update
                // program stops at every WARNING of a start, and a scanner's request during one is no reason to.
                LOGGER.info("Request refused: no Host header");
                return false;
            }

            String host = hostHeaders.get(0);

            // From WebConfig: in the web part of the separation there is no panel's database to read.
            {
                WebConfig.Panel panel = WebConfig.panel();
                if (panel.configured()) {
                    String configuredHost = panel.host();
                    String configuredPort = panel.port();

                    if (hostAllowed(host, configuredHost)) return true;

                    // The names the administrators' passkeys were made for: a server whose name changed in the DNS and
                    // not here (or that was never given one) keeps opening by the name its administrators use.
                    if (panel.passkeyNames().contains(hostName(host))) return true;

                    // Until 23/12/2026 any Host passed when the connection came from Cloudflare. Everyone can have a
                    // domain at Cloudflare and point it to this server's address: its requests come from the same
                    // addresses, so the panel opened by a stranger's name, past the owner's rule at Cloudflare that
                    // lets in only their own addresses (that rule is of the owner's domain). The name is compared
                    // whoever the connection comes from, as in DaemoxCP Mail.
                    LOGGER.info("Request refused: Host is " + host + ", "
                            + (isWildcardHost(configuredHost)
                               ? "and the panel address is " + configuredHost + " (listen everywhere), so only"
                                 + " localhost and this machine's own IP addresses are accepted "
                                 + localAddresses() + ". Set the panel's name in the terminal menu, option 2."
                               : "the panel answers to " + configuredHost + " (port " + configuredPort + ")"));
                }
            }
        } catch (Exception e) {
            LOGGER.log(java.util.logging.Level.WARNING, "check_host failed: " + e.getMessage(), e);
        }

        return false;
    }
}
