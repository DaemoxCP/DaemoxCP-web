package org.daemoxcp.web.system;

import org.daemoxcp.web.cloudflare.CloudflareManager;
import org.daemoxcp.web.cloudflare.CloudflareManager.DnsRecord;
import org.daemoxcp.web.i18n.I18n;
import org.json.JSONArray;
import org.json.JSONObject;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * A new subdomain's records at Cloudflare, copied from its parent's (26/11/2026).
 *
 * <p>The panel took the parent's first record of any type. A parent with A and AAAA gave the subdomain one of
 * the two: often the AAAA alone, so Cloudflare reached the origin over IPv6. An apex whose first record was an MX or
 * a TXT ended in "unsupported type". And a name with one record could never get the second, because the creation
 * refused any name that already had a record.
 *
 * <p>Here the subdomain gets every address record of its parent: each A and each AAAA, with their proxy settings,
 * or the CNAME when the parent is a CNAME. A record that is already there for the subdomain stays as it is: the same
 * type, or a CNAME, blocks it ({@link CloudflareManager#blocking}). A custom address must be a public IPv4 or IPv6
 * address, never a loopback, private, link-local, documentation or multicast one: Cloudflare would publish a name
 * that leads nowhere.
 */
public final class SubdomainDns {

    private SubdomainDns() {}

    /** The address records to copy: every A and AAAA; the CNAME only when there is none. Pure. */
    public static List<DnsRecord> addressRecords(List<DnsRecord> parent) {
        List<DnsRecord> out = new ArrayList<>();
        for (DnsRecord r : parent) if ("A".equals(r.type) || "AAAA".equals(r.type)) out.add(r);
        if (out.isEmpty()) for (DnsRecord r : parent) if ("CNAME".equals(r.type)) { out.add(r); break; }
        return out;
    }

    /**
     * A literal public address, IPv4 or IPv6, that a DNS record can point to; null otherwise. With a space at its edges
     * it is refused, never cleaned (rule r4; until 05/12/2026 it was trimmed).
     */
    public static InetAddress publicAddress(String text) {
        if (text == null || !text.equals(text.trim())) return null;
        InetAddress a = TrustedProxy.address(text);
        if (a == null || text.contains("%")) return null;
        if (a.isAnyLocalAddress() || a.isLoopbackAddress() || a.isLinkLocalAddress() || a.isSiteLocalAddress()
                || a.isMulticastAddress()) return null;
        byte[] b = a.getAddress();
        int b0 = b[0] & 0xff, b1 = b[1] & 0xff, b2 = b[2] & 0xff;
        if (a instanceof Inet4Address) {
            if (b0 == 0 || b0 >= 240) return null;                                  // this network, reserved, broadcast
            if (b0 == 100 && b1 >= 64 && b1 <= 127) return null;                     // shared (carrier-grade NAT)
            if ((b0 == 192 && b1 == 0 && b2 == 2) || (b0 == 198 && b1 == 51 && b2 == 100)
                    || (b0 == 203 && b1 == 0 && b2 == 113)) return null;              // documentation
            if (b0 == 198 && (b1 == 18 || b1 == 19)) return null;                     // benchmarking
            if (b0 == 192 && b1 == 0 && b2 == 0) return null;                         // protocol assignments
            return a;
        }
        if (a instanceof Inet6Address) {
            if ((b0 & 0xe0) != 0x20) return null;                                     // global unicast is 2000::/3 only
            if (b0 == 0x20 && b1 == 0x01 && b2 == 0x0d && (b[3] & 0xff) == 0xb8) return null; // 2001:db8::/32
            return a;
        }
        return null;
    }

    /**
     * Creates the subdomain's records: the parent's (sameIp), or one record for a custom address with the parent's
     * proxy setting. In the work part (CloudflareDns, SITES-OUT-OF-ROOT.md stage 6b): what happened, for root to say
     * ({@link #message}): {"said": something said} when nothing could be asked, otherwise {"made": [{"type", "content",
     * "proxied"}], "there": [{"type", "content"}] (one already there blocked it), "failed": [{"type", "why"}]}. Never
     * throws.
     */
    public static JSONObject create(CloudflareManager cf, String token, String zoneId, String fqdn, boolean sameIp, String custom) {
        String parentName = fqdn.substring(fqdn.indexOf('.') + 1);
        CloudflareManager.RecordList parent = cf.listRecords(token, zoneId, parentName);
        if (!parent.ok) return new JSONObject().put("said", CloudflareDns.said("server.vhost.cf.error", Map.of("error", CloudflareDns.why(parent.reason))));
        List<DnsRecord> from = addressRecords(parent.records);
        List<DnsRecord> wanted = new ArrayList<>();
        if (sameIp) {
            if (from.isEmpty()) return new JSONObject().put("said", CloudflareDns.said("server.vhost.cf.noParentRecord"));
            wanted.addAll(from);
        } else {
            InetAddress a = publicAddress(custom);
            if (a == null) return new JSONObject().put("said", CloudflareDns.said("server.vhost.cf.badIp"));
            boolean proxied = from.isEmpty() || from.get(0).proxied;
            // IPv6 as it was written (Java would spell out every zero); an IPv4 mapped into IPv6 as plain IPv4.
            String content = a instanceof Inet6Address ? custom.toLowerCase(java.util.Locale.ROOT) : a.getHostAddress();
            wanted.add(new DnsRecord(null, a instanceof Inet6Address ? "AAAA" : "A", fqdn, content, proxied, 1));
        }
        CloudflareManager.RecordList existing = cf.listRecords(token, zoneId, fqdn);
        if (!existing.ok) return new JSONObject().put("said", CloudflareDns.said("server.vhost.cf.error", Map.of("error", CloudflareDns.why(existing.reason))));
        List<DnsRecord> there = new ArrayList<>(existing.records);
        JSONArray made = new JSONArray(), blocked = new JSONArray(), failed = new JSONArray();
        for (DnsRecord r : wanted) {
            DnsRecord block = CloudflareManager.blocking(there, r.type);
            if (block != null) {
                blocked.put(new JSONObject().put("type", block.type).put("content", block.content));
                continue;
            }
            CloudflareManager.RecordOp op = cf.createRecord(token, zoneId, r.type, fqdn, r.content, r.proxied, 1);
            if (op.success) {
                made.put(new JSONObject().put("type", r.type).put("content", r.content).put("proxied", r.proxied));
                there.add(new DnsRecord(op.recordId, r.type, fqdn, r.content, r.proxied, 1));
            } else {
                failed.put(new JSONObject().put("type", r.type).put("why", CloudflareDns.why(op.reason)));
            }
        }
        return new JSONObject().put("made", made).put("there", blocked).put("failed", failed);
    }

    /**
     * A name that must lead straight to this server (the sites' FTP server: Cloudflare's proxy does not carry FTP): one
     * record for each address, never proxied. What it answers is {@link #create}'s; a record that is already the one wanted
     * is said in none of its lists.
     */
    static JSONObject straight(CloudflareManager cf, String token, String zoneId, String fqdn, List<String> addresses) {
        List<DnsRecord> wanted = new ArrayList<>();
        for (String text : addresses) {
            InetAddress a = publicAddress(text);
            if (a == null) return new JSONObject().put("said", CloudflareDns.said("server.vhost.cf.badIp"));
            wanted.add(new DnsRecord(null, a instanceof Inet6Address ? "AAAA" : "A", fqdn, text.toLowerCase(java.util.Locale.ROOT), false, 1));
        }
        CloudflareManager.RecordList existing = cf.listRecords(token, zoneId, fqdn);
        if (!existing.ok) return new JSONObject().put("said", CloudflareDns.said("server.vhost.cf.error", Map.of("error", CloudflareDns.why(existing.reason))));
        JSONArray made = new JSONArray(), blocked = new JSONArray(), failed = new JSONArray();
        for (DnsRecord r : wanted) {
            InetAddress address = publicAddress(r.content);
            if (existing.records.stream().anyMatch(x -> x.type.equals(r.type) && !x.proxied && address.equals(publicAddress(x.content)))) continue;
            DnsRecord block = CloudflareManager.blocking(existing.records, r.type);
            if (block != null) {
                blocked.put(new JSONObject().put("type", block.type).put("content", block.content));
                continue;
            }
            CloudflareManager.RecordOp op = cf.createRecord(token, zoneId, r.type, fqdn, r.content, false, 1);
            if (op.success) made.put(new JSONObject().put("type", r.type).put("content", r.content).put("proxied", false));
            else failed.put(new JSONObject().put("type", r.type).put("why", CloudflareDns.why(op.reason)));
        }
        return new JSONObject().put("made", made).put("there", blocked).put("failed", failed);
    }

    /** The keys the work part may say about a subdomain's records. */
    static final java.util.Set<String> SAID = java.util.Set.of("server.vhost.cf.error", "server.vhost.cf.noParentRecord",
            "server.vhost.cf.badIp", "server.vhost.cf.noAccount", "server.vhost.cf.noZone");

    /** The types a subdomain's record may have. */
    private static final java.util.Set<String> TYPES = java.util.Set.of("A", "AAAA", "CNAME");

    /**
     * The page's message about a new subdomain's records, in root, from what the work part answered ({@link #create},
     * through CloudflareDns): each value checked (a record's type one of A, AAAA, CNAME, every text printable and
     * bounded); an answer that is not one of these said as such, never shown as it came.
     */
    public static String message(JSONObject answer, String fqdn) {
        if (answer.has("said")) {
            org.daemoxcp.web.i18n.Translated s = CloudflareDns.said(answer.opt("said"), SAID);
            return s == null ? I18n.tr("server.work.badAnswer") : s.here();
        }
        JSONArray made = answer.optJSONArray("made"), there = answer.optJSONArray("there"), failed = answer.optJSONArray("failed");
        if (made == null || there == null || failed == null || made.length() + there.length() + failed.length() > CloudflareDns.MAX_ITEMS)
            return I18n.tr("server.work.badAnswer");
        List<String> done = new ArrayList<>(), notDone = new ArrayList<>();
        for (int i = 0; i < made.length(); i++) {
            JSONObject r = made.optJSONObject(i);
            if (r == null || !CloudflareDns.addressContent(r.optString("type"), r.optString("content")) || !(r.opt("proxied") instanceof Boolean))
                return I18n.tr("server.work.badAnswer");
            done.add(r.getString("type") + " " + fqdn + " → " + r.getString("content")
                    + (r.getBoolean("proxied") ? " (proxied)" : " (DNS only)"));
        }
        for (int i = 0; i < there.length(); i++) {
            JSONObject r = there.optJSONObject(i);
            if (r == null || !r.optString("type").matches("[A-Z]{1,10}")) return I18n.tr("server.work.badAnswer");
            notDone.add(I18n.tr("server.cfw.exists", Map.of("type", r.getString("type"), "name", fqdn, "content", CloudflareDns.plain(r.optString("content")))));
        }
        for (int i = 0; i < failed.length(); i++) {
            JSONObject r = failed.optJSONObject(i);
            org.daemoxcp.web.i18n.Translated why = r == null ? null : CloudflareDns.reason(r.opt("why"));
            if (why == null || !TYPES.contains(r.optString("type"))) return I18n.tr("server.work.badAnswer");
            notDone.add(r.getString("type") + ": " + why.here());
        }
        String out = done.isEmpty() ? "" : I18n.tr("server.vhost.cf.created", Map.of("record", String.join(", ", done)));
        if (!notDone.isEmpty()) out = (out.isEmpty() ? "" : out + " ") + "Cloudflare: " + String.join("; ", notDone);
        return out;
    }
}
