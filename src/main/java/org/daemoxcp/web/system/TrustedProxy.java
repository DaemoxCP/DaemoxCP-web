package org.daemoxcp.web.system;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Which headers can be trusted, and from whom.
 *
 * <p>The panel sits behind Cloudflare: every request arrives from the address of an edge
 * node, and the real address of whoever is knocking is in {@code CF-Connecting-IP}. A header,
 * however, is text the requester chooses: if the panel always believes it, anyone who
 * manages to talk directly to the origin can write any address they like into it
 * and so forge the logs and never hit the attempt limit, by changing it on
 * every try.
 *
 * <p>So there is only one rule: <strong>the header counts only if whoever sent it is
 * a trusted proxy</strong>, that is, if the TCP address of the connection falls in one of the
 * ranges below. Otherwise the TCP address applies and the headers are ignored.
 *
 * <p>The comparison is <strong>bit by bit against the CIDR</strong>, not a comparison of string
 * prefixes: "104.16.0.0/13" also includes 104.23.255.255, which does not start with "104.16".
 *
 * <p>The Cloudflare ranges in use come from {@link CloudflareRanges}, which since 26/11/2026 keeps them up to date
 * from Cloudflare's official lists once a day, with the checks that keep a broken or strange answer out (the owner's
 * decision: until then they were only compared, and corrected by hand). The ranges written below are where a new
 * server starts from, before its first check.
 */
public final class TrustedProxy {

    private TrustedProxy() { }

    public static final String URL_V4 = "https://www.cloudflare.com/ips-v4";
    public static final String URL_V6 = "https://www.cloudflare.com/ips-v6";

    /** When the ranges written below were aligned with the official ones, by hand (checked again on 26/11/2026). */
    public static final String ALIGNED_ON = "2026-09-02";

    /** Cloudflare IPv4 ranges — {@value #URL_V4} */
    private static final List<String> CLOUDFLARE_V4 = List.of(
        "173.245.48.0/20",
        "103.21.244.0/22",
        "103.22.200.0/22",
        "103.31.4.0/22",
        "141.101.64.0/18",
        "108.162.192.0/18",
        "190.93.240.0/20",
        "188.114.96.0/20",
        "197.234.240.0/22",
        "198.41.128.0/17",
        "162.158.0.0/15",
        "104.16.0.0/13",
        "104.24.0.0/14",
        "172.64.0.0/13",
        "131.0.72.0/22"
    );

    /** Cloudflare IPv6 ranges — {@value #URL_V6} */
    private static final List<String> CLOUDFLARE_V6 = List.of(
        "2400:cb00::/32",
        "2606:4700::/32",
        "2803:f800::/32",
        "2405:b500::/32",
        "2405:8100::/32",
        "2a06:98c0::/29",
        "2c0f:f248::/32"
    );

    /*
     * Only Cloudflare. Loopback is not here since the security review of 01/12/2026 (F53): no proxy sits on this machine,
     * the panel listens on its own port, and whoever reaches that port from the machine itself (a jail's root, a service's
     * user, a site's PHP where pf lets it) wrote any address into CF-Connecting-IP and had it taken: fail2ban then blocked
     * that address on every port (an administrator's, a Cloudflare edge's), and its own blocks and limits were dodged.
     * From loopback the connection's own address counts, as from anywhere else. 10.0.0.0/8, 172.16.0.0/12 and
     * 192.168.0.0/16 are not here either: every range declared trusted is a range from which someone can forge their own
     * address; if one day a proxy appeared in front of the panel, its address must be added here, and only that one.
     */

    /** The ranges compiled into the panel: where a new server starts from, before its first check. */
    public static List<String> builtInV4() { return CLOUDFLARE_V4; }
    public static List<String> builtInV6() { return CLOUDFLARE_V6; }

    // ---------- recognition ----------

    /**
     * Interprets a string as a <em>literal</em> IP address, without ever resolving names.
     *
     * <p>{@code InetAddress.ofLiteral} rejects "cloudflare.com", "1.2.3.4:2096" and "[1.2.3.4]":
     * a trust decision must not be able to depend on a DNS resolution. A v4 address
     * mapped into v6 ({@code ::ffff:188.114.97.7}), as can arrive from a dual-stack
     * socket, comes back here as a 4-byte v4 address and is compared with the right v4 ranges.
     *
     * @return the address, or null if the string is not an IP address
     */
    public static InetAddress address(String text) {
        if (text == null) return null;
        String t = text.trim();
        if (t.isEmpty() || t.length() > 45) return null;
        try {
            return InetAddress.ofLiteral(t);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** True if the string is a valid literal IP address. */
    public static boolean isAddress(String text) {
        return address(text) != null;
    }

    /** True if the address belongs to Cloudflare, that is, if its forwarding headers can be trusted. */
    public static boolean isTrusted(String text) {
        return isTrusted(address(text));
    }

    public static boolean isTrusted(InetAddress a) {
        if (a == null) return false;
        byte[] b = a.getAddress();
        if (b.length != 4 && b.length != 16) return false;
        return CloudflareRanges.covers(a);
    }

    /**
     * Compares the bits of an address against a CIDR.
     *
     * <p>The bytes fully covered by the prefix must match; of the byte the prefix ends in, only
     * the high bits given by the prefix are compared. The bytes beyond the prefix do not count.
     */
    static boolean inCidr(byte[] address, String cidr) {
        try {
            int slash = cidr.indexOf('/');
            if (slash < 0) return false;
            InetAddress network = address(cidr.substring(0, slash));
            if (network == null) return false;
            byte[] r = network.getAddress();
            if (r.length != address.length) return false;

            int prefix = Integer.parseInt(cidr.substring(slash + 1).trim());
            if (prefix < 0 || prefix > address.length * 8) return false;

            int wholeBytes = prefix / 8;
            int bitsLeft = prefix % 8;
            for (int i = 0; i < wholeBytes; i++) {
                if (address[i] != r[i]) return false;
            }
            if (bitsLeft > 0) {
                int mask = 0xFF << (8 - bitsLeft);
                if ((address[wholeBytes] & mask) != (r[wholeBytes] & mask)) return false;
            }
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    // ---------- comparison with the official lists ----------

    /** A line enters the list only if it has the shape of a CIDR. Nothing from an error page gets through. */
    private static final Pattern SHAPE_V4 = Pattern.compile("^\\d{1,3}(\\.\\d{1,3}){3}/\\d{1,2}$");
    private static final Pattern SHAPE_V6 = Pattern.compile("^[0-9A-Fa-f:]{2,45}/\\d{1,3}$");

    /**
     * The minimum number of ranges a list must have to be taken as a real response.
     *
     * <p>It guards against a failure that would disguise itself as good news: if the response
     * were an error page, no line would pass the checks, the official list would come out
     * empty, and the comparison would say "zero ranges missing" — that is, green, exactly in
     * the case where nothing was checked. Cloudflare has published for years at least
     * 15 v4 ranges and 7 v6 ones: a list with fewer than 5 entries is far more likely a broken
     * response than a real change, and when in doubt we say "I do not know", not "all good".
     */
    public static final int MIN_CREDIBLE = 5;

    /**
     * Downloads the two official lists, with the checks of {@link #filter}: {@code checked=false} with the reason if
     * either could not be read, otherwise the two lists and how many lines were thrown away. "I could not read" is a
     * different answer from "nothing changed", and must not look like it. The addresses are passed in so that the
     * outcomes that matter, above all the ones that go wrong, can be tested without the Internet.
     */
    static JSONObject download(String urlV4, String urlV6) {
        // The root part of a panel with a work part (ROOT-REDUCTION.md stage 7): the work part downloads the official
        // lists, root takes its answer through its own filters, and never downloads itself (decision 3 (a)).
        if (WorkPart.used() && URL_V4.equals(urlV4) && URL_V6.equals(urlV6)) {
            try {
                return checkedAnswer(WorkPart.fetch("cloudflare_lists", 90));
            } catch (java.io.IOException e) {
                return new JSONObject().put("checked", false).put("error", "network").put("url", urlV4).put("status", 0)
                        .put("valid", 0).put("discarded", 0).put("detail", "WorkPartNotAvailable");
            }
        }
        return downloadHere(urlV4, urlV6);
    }

    /** The work part's side: the official lists, from its own addresses (never ones root names). */
    public static JSONObject downloadOfficial() {
        return downloadHere(URL_V4, URL_V6);
    }

    private static final Pattern DETAIL = Pattern.compile("[A-Za-z0-9_.$]{0,80}");

    /**
     * The work part's answer as root takes it: the lists through the same filters as a download (a line of another shape
     * throws the whole answer away), the counts as numbers, the reasons from their closed lists. Pure.
     */
    static JSONObject checkedAnswer(JSONObject a) {
        JSONObject bad = new JSONObject().put("checked", false).put("error", "network").put("url", URL_V4).put("status", 0)
                .put("valid", 0).put("discarded", 0).put("detail", "WorkPartAnswer");
        if (a == null) return bad;
        if (!a.optBoolean("checked", false)) {
            String error = a.optString("error", ""), url = a.optString("url", ""), detail = a.optString("detail", "");
            if (!java.util.Set.of("status", "few", "network").contains(error) || !(URL_V4.equals(url) || URL_V6.equals(url))
                    || !DETAIL.matcher(detail).matches()) return bad;
            return new JSONObject().put("checked", false).put("error", error).put("url", url).put("status", clamp(a.optInt("status", 0), 999))
                    .put("valid", clamp(a.optInt("valid", 0), 100000)).put("discarded", clamp(a.optInt("discarded", 0), 100000)).put("detail", detail);
        }
        JSONArray v4 = a.optJSONArray("v4"), v6 = a.optJSONArray("v6");
        if (v4 == null || v6 == null || v4.length() > 1000 || v6.length() > 1000) return bad;
        List<String> l4 = new ArrayList<>(), l6 = new ArrayList<>();
        for (int i = 0; i < v4.length(); i++) l4.add(v4.optString(i, ""));
        for (int i = 0; i < v6.length(); i++) l6.add(v6.optString(i, ""));
        Filtered f4 = filter(String.join("\n", l4), false), f6 = filter(String.join("\n", l6), true);
        if (f4.discarded() > 0 || f6.discarded() > 0 || f4.cidr().size() != l4.size() || f6.cidr().size() != l6.size()
                || f4.cidr().size() < MIN_CREDIBLE || f6.cidr().size() < MIN_CREDIBLE) return bad;
        return new JSONObject().put("checked", true).put("v4", new JSONArray(f4.cidr())).put("v6", new JSONArray(f6.cidr()))
                .put("discardedV4", clamp(a.optInt("discardedV4", 0), 100000)).put("discardedV6", clamp(a.optInt("discardedV6", 0), 100000));
    }

    private static int clamp(int v, int max) { return Math.max(0, Math.min(v, max)); }

    private static JSONObject downloadHere(String urlV4, String urlV6) {
        JSONObject r = new JSONObject();
        try {
            HttpClient cl = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(10))
                    // No following of redirects: a trust list is taken from the address that
                    // was chosen, not from wherever that address decides to send us.
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();
            Downloaded v4 = download(cl, urlV4, false);
            Downloaded v6 = download(cl, urlV6, true);
            Downloaded failed = v4.error != null ? v4 : v6.error != null ? v6 : null;
            if (failed != null) return r.put("checked", false).put("error", failed.error).put("url", failed.url)
                    .put("status", failed.status).put("valid", failed.valid).put("discarded", failed.discarded).put("detail", failed.detail);
            return r.put("checked", true).put("v4", new JSONArray(v4.cidr)).put("v6", new JSONArray(v6.cidr))
                    .put("discardedV4", v4.discarded).put("discardedV6", v6.discarded);
        } catch (Exception e) {
            return r.put("checked", false).put("error", "network").put("url", urlV4).put("detail", e.getClass().getSimpleName());
        }
    }

    /**
     * Outcome of a download: either the valid CIDRs, or why nothing is known, as a code with its details ("status": the
     * answer was not 200; "few": too few valid ranges; "network": no answer). The page and the report put it in words in
     * their reader's language ({@link CloudflareRanges#errorWords}), the log in English ({@link CloudflareRanges#errorText}).
     */
    private record Downloaded(List<String> cidr, int discarded, String error, String url, int status, int valid, String detail) {
        Downloaded(List<String> cidr, int discarded) {
            this(cidr, discarded, null, "", 0, 0, "");
        }
    }

    private static Downloaded download(HttpClient cl, String url, boolean v6) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(15))
                    .header("User-Agent", "DaemoxCP-Web (proxy range check)")
                    .GET().build();
            HttpResponse<String> res = cl.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() != 200) return new Downloaded(null, 0, "status", url, res.statusCode(), 0, "");

            Filtered f = filter(res.body(), v6);
            if (f.cidr.size() < MIN_CREDIBLE) return new Downloaded(null, f.discarded, "few", url, 200, f.cidr.size(), "");
            return new Downloaded(f.cidr, f.discarded);
        } catch (Exception e) {
            return new Downloaded(null, 0, "network", url, 0, 0, e.getClass().getSimpleName());
        }
    }

    /** What survived the filters, and how many lines were thrown away. */
    record Filtered(List<String> cidr, int discarded) { }

    /**
     * Keeps only the lines that have the shape of a CIDR of the expected family.
     *
     * <p>Two filters, not one: first the <em>shape</em> (no line from an HTML error page gets
     * through), then the fact that it really is a CIDR with a literal network and a prefix
     * in the right range. It is the point where it is decided what may enter a comparison
     * about trust, so it is kept separate on purpose, to be able to test it on its own.
     */
    static Filtered filter(String body, boolean v6) {
        List<String> good = new ArrayList<>();
        int discarded = 0;
        if (body != null) {
            for (String line : body.split("\\R")) {
                String t = line.trim();
                if (t.isEmpty()) continue;
                boolean shape = v6 ? SHAPE_V6.matcher(t).matches() : SHAPE_V4.matcher(t).matches();
                if (!shape || !validCidr(t, v6)) { discarded++; continue; }
                good.add(t);
            }
        }
        return new Filtered(good, discarded);
    }

    /** A CIDR is valid if the network is a literal address of the expected family and the prefix fits. */
    static boolean validCidr(String cidr, boolean v6) {
        int slash = cidr.indexOf('/');
        if (slash < 0) return false;
        InetAddress network = address(cidr.substring(0, slash));
        if (network == null) return false;
        int length = network.getAddress().length;
        if (v6 ? length != 16 : length != 4) return false;
        try {
            int p = Integer.parseInt(cidr.substring(slash + 1));
            return p >= 0 && p <= length * 8;
        } catch (NumberFormatException e) {
            return false;
        }
    }
}
