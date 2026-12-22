package org.daemoxcp.web.webserver;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;

/**
 * Who sent a request: the address that really connected, the visitor's address when it came through Cloudflare
 * (only from Cloudflare's addresses), and the browser's user agent.
 *
 * <p>Split out of {@link SSLWebServer} (CLASS-SPLIT.md, stage 3).
 */
public final class RequestOrigin {

    private RequestOrigin() {}

    /**
     * The User-Agent, or an empty string if it is missing.
     *
     * <p>It used to be {@code headers.get("User-Agent").toString()}: {@code Headers.get} returns
     * null when the header is not there — measured — so a request without a User-Agent
     * made the function blow up. And when it was there, {@code toString()} of a list produced
     * the bracketed form ({@code [Mozilla/5.0 ...]}), which ended up like that in the session.
     */
    public static String getUserAgent(HttpExchange exchange) {
        String ua = exchange.getRequestHeaders().getFirst("User-Agent");
        return ua == null ? "" : ua.trim();
    }

    /**
     * The address of the connection itself, as pf sees it: behind Cloudflare, Cloudflare's, not the visitor's. For the
     * family the sites and the panel accept (ServerAddressesApi), where the question is which family would shut this
     * connection out. Null when unknown.
     */
    public static String tcpPeer(HttpExchange request) {
        try {
            java.net.InetSocketAddress sa = request.getRemoteAddress();
            return sa == null || sa.getAddress() == null ? null : sa.getAddress().getHostAddress();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * The address of whoever made the request.
     *
     * <p>The panel sits behind Cloudflare: the TCP address is that of an edge node, and
     * the real one is in {@code CF-Connecting-IP}. But a header is written by whoever sends the
     * request, so it is trusted <strong>only if the connection really comes from a trusted
     * proxy</strong> (see {@link org.daemoxcp.web.system.TrustedProxy}). Without this condition
     * anyone who manages to talk directly to the origin could write whatever address they
     * like: it would falsify the logs and, by changing it at every attempt, it would never
     * end up in the limit of five failed attempts.
     *
     * <p>Among the headers {@code CF-Connecting-IP} is preferred, which Cloudflare always sets
     * on its own. From {@code X-Forwarded-For} the last entry that is not itself a trusted
     * proxy is taken: the first ones may have been added by the requester and pass
     * through the proxy as they are.
     *
     * <p>Every value read must be a literal IP address, otherwise it is ignored: the keys of
     * the attempt limit and the log lines end up in this string.
     *
     * @return an IP address in normal form (without brackets), never null
     */
    public static String getRealIpAddress(HttpExchange request) {
        String tcp = "";
        try {
            java.net.InetSocketAddress sa = request.getRemoteAddress();
            if (sa != null && sa.getAddress() != null) tcp = sa.getAddress().getHostAddress();
        } catch (Exception ignored) {
            // An unreadable remote address must not bring the request down.
        }

        if (!org.daemoxcp.web.system.TrustedProxy.isTrusted(tcp)) {
            // It is not a trusted proxy: the forwarding headers count for nothing.
            return tcp;
        }

        Headers h = request.getRequestHeaders();

        String cf = cleanIp(h.getFirst("CF-Connecting-IP"));
        if (cf != null) return cf;

        String realIp = cleanIp(h.getFirst("X-Real-IP"));
        if (realIp != null) return realIp;

        String xff = h.getFirst("X-Forwarded-For");
        if (xff != null) {
            String[] entries = xff.split(",");
            // From the right: the trusted proxies at the end are discarded and the first
            // address that is not one is taken. Starting from the left would mean trusting
            // the entry that the requester may have put there himself.
            for (int i = entries.length - 1; i >= 0; i--) {
                String v = cleanIp(entries[i]);
                if (v == null) continue;
                if (!org.daemoxcp.web.system.TrustedProxy.isTrusted(v)) return v;
            }
        }

        // The proxy is trusted but did not say on whose behalf: its own address remains.
        return tcp;
    }

    /** The normalized value if it is a literal IP address, otherwise null. */
    private static String cleanIp(String value) {
        java.net.InetAddress a = org.daemoxcp.web.system.TrustedProxy.address(value);
        return a == null ? null : a.getHostAddress();
    }
}
