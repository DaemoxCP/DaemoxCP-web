package org.daemoxcp.web.system;

import org.daemoxcp.web.cloudflare.CloudflareManager;
import org.daemoxcp.web.cloudflare.CloudflareManager.DnsRecord;
import org.daemoxcp.web.cloudflare.CloudflareManager.RecordList;
import org.daemoxcp.web.db.DatabaseManager.CloudflareAccount;
import org.daemoxcp.web.i18n.Translated;
import org.daemoxcp.web.security.PemTls;
import org.json.JSONArray;
import org.json.JSONObject;

import javax.naming.Context;
import javax.naming.NameNotFoundException;
import javax.naming.NamingEnumeration;
import javax.naming.NamingException;
import javax.naming.directory.Attribute;
import javax.naming.directory.Attributes;
import javax.naming.directory.DirContext;
import javax.naming.directory.InitialDirContext;
import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Hashtable;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The panel's DNS at Cloudflare, done by the work part and asked by root (SITES-OUT-OF-ROOT.md stage 6b): the TXT
 * records of a Let's Encrypt order and the questions to their zone's name servers, the "New site" form's look-up, a new
 * subdomain's records, what a site's deletion removes. Root holds no Cloudflare token and reads no answer of
 * Cloudflare's: it asks over the internal call {@link #CALL} and checks every value that comes back (AcmeDns,
 * VirtualHost, CreateVhost, VhostParentCertificates). Until 05/12/2026 root did all of it itself, with the accounts'
 * tokens it asked the work part for, and ran drill as root against the name servers.
 *
 * <p>What the work part says to be shown is a language key with its values ({@link #said}), never a text: root
 * translates it in the language of its request, with only the keys it expects and each value made printable.
 */
public final class CloudflareDns {

    private static final Logger LOGGER = Logger.getLogger(CloudflareDns.class.getName());

    private CloudflareDns() {}

    /** The internal call's name (WorkPartMain). */
    public static final String CALL = "cloudflare_dns";

    /** The most names, records or values one question carries: a site has a handful. */
    public static final int MAX_ITEMS = 200;

    // ===================== the work part's side =====================

    /** The Cloudflare client; the tests give one of their own. */
    static CloudflareManager cf = new CloudflareManager();
    /** The panel's Cloudflare accounts: the work part's own database. */
    static Supplier<List<CloudflareAccount>> accounts = () ->
            org.daemoxcp.web.Main.dbManager == null ? List.of() : org.daemoxcp.web.Main.dbManager.listCloudflareAccounts();
    /** The name servers' port; the tests give their DNS server's. */
    static int port = 53;
    /** This machine's addresses, to tell a record that leads here; the tests give their own. */
    static Supplier<Set<InetAddress>> localAddresses = CloudflareDns::interfaceAddresses;
    /** How a TXT question is asked of a name server, by its name; the tests give their own. */
    interface TxtQuestion { List<String> ask(String server, int port, String name); }
    static TxtQuestion txt = CloudflareDns::jndiTxt;

    /** The internal call: {"op": ..., ...}. An operation it does not know, or a value not right: an exception (a 500, nothing said). */
    public static JSONObject serve(JSONObject a) {
        return switch (a.optString("op")) {
            case "zones" -> zones(a);
            case "add" -> add(a);
            case "visible" -> visible(a);
            case "remove" -> remove(a);
            case "parent" -> parent(a);
            case "subdomain" -> subdomain(a);
            case "straight" -> straight(a);
            case "site_plan" -> sitePlan(a);
            case "site_remove" -> siteRemove(a);
            default -> throw new IllegalArgumentException("not an operation of " + CALL);
        };
    }

    /** Something to say, as a language key and its values: translated by root. A value may itself be something said ({@link #why}). */
    static JSONObject said(String key, Map<String, ?> values) {
        JSONObject v = new JSONObject();
        for (Map.Entry<String, ?> e : values.entrySet())
            v.put(e.getKey(), e.getValue() instanceof JSONObject o ? o : String.valueOf(e.getValue()));
        return new JSONObject().put("key", key).put("values", v);
    }

    /**
     * Cloudflare's reason as the work part sends it: something said (its key and values) when the words are the panel's,
     * Cloudflare's own words as a string; root translates the first in the language of whoever reads it ({@link #reason}).
     * Never the text the work part would make, in its own language.
     */
    static Object why(CloudflareManager.Reason r) {
        if (r == null) return "";
        return r.key() == null ? String.valueOf(r.words()) : said(r.key(), r.values());
    }

    static JSONObject said(String key) {
        return said(key, Map.of());
    }

    /** The names of a question: each a host name, at most MAX_ITEMS; otherwise IllegalArgumentException. */
    private static List<String> names(JSONArray a) {
        if (a == null || a.length() > MAX_ITEMS) throw new IllegalArgumentException("not a list of names");
        List<String> out = new ArrayList<>();
        for (int i = 0; i < a.length(); i++) {
            String n = a.optString(i, "");
            if (!PemTls.dnsName(n) || n.length() > 253) throw new IllegalArgumentException("not a name");
            out.add(n);
        }
        return out;
    }

    /** A record's name of an order: _acme-challenge. and a host name. */
    private static String challengeName(String n) {
        if (n == null || !n.startsWith(AcmeOrder.PREFIX) || !PemTls.dnsName(n.substring(AcmeOrder.PREFIX.length())) || n.length() > 253)
            throw new IllegalArgumentException("not a challenge's name");
        return n;
    }

    private static String id(String s) {
        if (!CloudflareManager.isCloudflareId(s)) throw new IllegalArgumentException("not an identifier");
        return s;
    }

    private static CloudflareAccount account(int id) {
        List<CloudflareAccount> all = accounts.get();
        if (all != null) for (CloudflareAccount x : all)
            if (x.id == id && x.apiToken != null && !x.apiToken.isBlank()) return x;
        return null;
    }

    private static String label(CloudflareAccount a) {
        return a.label == null || a.label.isBlank() ? "#" + a.id : a.label;
    }

    /**
     * {"names": [...]}: the zone of each name among the panel's accounts, the most specific one when two accounts hold
     * a zone of it (example.org in one, shop.example.org in another): {"zones": {name: {"account", "label", "zone",
     * "zoneName"}}}, or {"refused": said} that says which name none of them holds. When no account holds it and
     * Cloudflare refused or did not answer for one of them (a token revoked, the network down), that is said instead,
     * with Cloudflare's reason: the zone may well be there. A zone found in one account is used even when another
     * failed: a site's renewal does not wait for an account it does not need.
     */
    static JSONObject zones(JSONObject a) {
        List<String> names = names(a.optJSONArray("names"));
        List<CloudflareAccount> all = new ArrayList<>();
        List<CloudflareAccount> given = accounts.get();
        if (given != null) for (CloudflareAccount x : given) if (x.apiToken != null && !x.apiToken.isBlank()) all.add(x);
        if (all.isEmpty()) return new JSONObject().put("refused", said("server.acme.noAccount"));
        JSONObject out = new JSONObject();
        for (String name : names) {
            CloudflareAccount bestAccount = null;
            String bestZone = null, bestName = null, failedAccount = null;
            Object failedWhy = null;
            for (CloudflareAccount x : all) {
                CloudflareManager.ZoneLookup z = cf.findZone(x.apiToken, name);
                if (z.failed) {
                    failedAccount = label(x);
                    failedWhy = why(z.reason);
                }
                if (!z.found || !CloudflareManager.isCloudflareId(z.zoneId) || z.zoneName == null) continue;
                if (bestName == null || z.zoneName.length() > bestName.length()) {
                    bestAccount = x;
                    bestZone = z.zoneId;
                    bestName = z.zoneName.toLowerCase(Locale.ROOT);
                }
            }
            if (bestName == null && failedWhy != null)
                return new JSONObject().put("refused", said("server.acme.cfFailed", Map.of("name", name, "account", failedAccount, "why", failedWhy)));
            if (bestName == null) return new JSONObject().put("refused", said("server.acme.noZone", Map.of("name", name)));
            out.put(name, new JSONObject().put("account", bestAccount.id).put("label", label(bestAccount))
                    .put("zone", bestZone).put("zoneName", bestName));
        }
        return new JSONObject().put("zones", out);
    }

    /** {"account", "zone", "name", "value"}: the order's TXT record written, {"record": id}, or {"refused": said}. */
    static JSONObject add(JSONObject a) {
        String zone = id(a.optString("zone")), name = challengeName(a.optString("name")), value = a.optString("value");
        if (!AcmeOrder.challengeValue(value)) throw new IllegalArgumentException("not a challenge's value");
        CloudflareAccount x = account(a.optInt("account", 0));
        if (x == null)
            return new JSONObject().put("refused", said("server.acme.why.cfNotWritten", Map.of("name", name, "why", said("server.vhost.dns.accountGone"))));
        CloudflareManager.RecordOp op = cf.addTxtRecord(x.apiToken, zone, name, value, AcmeDns.TTL);
        if (!op.success)
            return new JSONObject().put("refused", said("server.acme.why.cfNotWritten", Map.of("name", name, "why", why(op.reason))));
        // A success without an id of Cloudflare's shape: its own words would say "created", which it may not be.
        if (!CloudflareManager.isCloudflareId(op.recordId))
            return new JSONObject().put("refused", said("server.acme.why.cfNotWritten", Map.of("name", name, "why", said("server.acme.why.noRecordId"))));
        return new JSONObject().put("record", op.recordId);
    }

    /**
     * {"records": [{"account", "zone", "zoneName", "name", "value"}], "seconds", "every"}: {} when every name server of
     * each record's zone answers with its value, otherwise {"refused": said} with which record is not seen after the
     * seconds given. Each name server asked directly, as Let's Encrypt will: from the work part, in Java (it runs no
     * command), never from root.
     */
    static JSONObject visible(JSONObject a) {
        JSONArray rs = a.optJSONArray("records");
        if (rs == null || rs.isEmpty() || rs.length() > MAX_ITEMS) throw new IllegalArgumentException("not a list of records");
        long seconds = a.optLong("seconds", -1), every = a.optLong("every", -1);
        if (seconds < 1 || seconds > 900 || every < 1 || every > 60) throw new IllegalArgumentException("not a wait");
        record Seen(String zone, String name, String value) {}
        List<Seen> records = new ArrayList<>();
        Map<String, List<String>> servers = new LinkedHashMap<>();
        for (int i = 0; i < rs.length(); i++) {
            JSONObject r = rs.optJSONObject(i);
            if (r == null) throw new IllegalArgumentException("not a record");
            String zone = id(r.optString("zone")), name = challengeName(r.optString("name")), value = r.optString("value");
            String zoneName = r.optString("zoneName");
            if (!AcmeOrder.challengeValue(value) || !PemTls.dnsName(zoneName)) throw new IllegalArgumentException("not a record");
            records.add(new Seen(zone, name, value));
            if (servers.containsKey(zone)) continue;
            CloudflareAccount x = account(r.optInt("account", 0));
            if (x == null)
                return new JSONObject().put("refused", said("server.acme.why.nsUnknown", Map.of("zone", zoneName, "why", said("server.vhost.dns.accountGone"))));
            CloudflareManager.NameServers ns = cf.zoneNameServers(x.apiToken, zone);
            if (!ns.ok || ns.names == null || ns.names.isEmpty())
                return new JSONObject().put("refused", said("server.acme.why.nsUnknown", Map.of("zone", zoneName, "why", why(ns.reason))));
            for (String n : ns.names)
                if (!PemTls.dnsName(n)) return new JSONObject().put("refused", said("server.acme.why.nsUnknown", Map.of("zone", zoneName, "why", said("server.acme.why.notNameServer"))));
            servers.put(zone, ns.names);
        }
        long end = System.nanoTime() + Duration.ofSeconds(seconds).toNanos();
        Map<String, String> missing;
        do {
            missing = null;
            for (Seen s : records) {
                for (String ns : servers.get(s.zone()))
                    if (!answers(ns, s.name(), s.value())) {
                        missing = Map.of("name", s.name(), "server", ns);
                        break;
                    }
                if (missing != null) break;
            }
            if (missing == null) return new JSONObject();
            try {
                Thread.sleep(Duration.ofSeconds(every).toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return new JSONObject().put("refused", said("server.acme.why.interrupted", missing));
            }
        } while (System.nanoTime() < end);
        Map<String, Object> values = new LinkedHashMap<>(missing);
        values.put("seconds", seconds);
        return new JSONObject().put("refused", said("server.acme.why.nsNoAnswer", values));
    }

    /** True when the name server answers the TXT question with this value among its values. */
    static boolean answers(String nameServer, String name, String value) {
        List<String> values = txt.ask(nameServer, port, name);
        return values != null && values.contains(value);
    }

    /**
     * The TXT values a name server gives for the name: each of its addresses (the name resolved by the system,
     * /etc/hosts first) asked until one answers; null when none does.
     */
    static List<String> jndiTxt(String server, int port, String name) {
        InetAddress[] addresses;
        try {
            addresses = InetAddress.getAllByName(server);
        } catch (Exception e) {
            return null;
        }
        for (InetAddress ad : addresses) {
            List<String> values = jndiTxt(ad, port, name);
            if (values != null) return values;
        }
        return null;
    }

    /**
     * The TXT values the server gives for the name, through Java's own DNS client (JNDI's DNS provider): one value per
     * record; an empty list when the name has none (NXDOMAIN too); null when the server does not answer. Nothing is
     * cached: each question goes to the server. JNDI writes a string with a space, a quote or nothing in it between
     * quotes, and the strings of one record separated by a space: a challenge's value is one string of 43 characters
     * without either, and comes as it is.
     */
    static List<String> jndiTxt(InetAddress server, int port, String name) {
        return jndi(url(server, port), name, "TXT");
    }

    /** A name server's address as JNDI wants it. Pure. */
    static String url(InetAddress server, int port) {
        String host = server.getHostAddress();
        int pct = host.indexOf('%');
        if (pct >= 0) host = host.substring(0, pct);
        return "dns://" + (server instanceof Inet6Address ? "[" + host + "]" : host) + ":" + port;
    }

    /** The values of one type for the name; "dns:" asks the server's own resolver. */
    static List<String> jndi(String url, String name, String type) {
        Hashtable<String, String> env = new Hashtable<>();
        env.put(Context.INITIAL_CONTEXT_FACTORY, "com.sun.jndi.dns.DnsContextFactory");
        env.put(Context.PROVIDER_URL, url);
        env.put("com.sun.jndi.dns.timeout.initial", "2000");
        env.put("com.sun.jndi.dns.timeout.retries", "2");
        DirContext ctx = null;
        try {
            ctx = new InitialDirContext(env);
            Attributes attributes = ctx.getAttributes(name + ".", new String[]{type});
            Attribute t = attributes.get(type);
            List<String> out = new ArrayList<>();
            if (t != null) for (NamingEnumeration<?> e = t.getAll(); e.hasMore(); ) out.add(unquoted(String.valueOf(e.next())));
            return out;
        } catch (NameNotFoundException e) {
            return List.of();
        } catch (NamingException | RuntimeException e) {
            return null;
        } finally {
            if (ctx != null) try { ctx.close(); } catch (NamingException ignored) { }
        }
    }

    /** A TXT value as JNDI gives it: a string with a space or none at all comes quoted. Pure. */
    static String unquoted(String v) {
        return v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"") ? v.substring(1, v.length() - 1) : v;
    }

    /**
     * {"account", "zone", "record", "name", "value"}: an order's record removed, only when Cloudflare shows under the
     * id the order's own TXT record (its name and its value): the id alone never decides what goes. A record whose id
     * never came back to root ("record" empty: the work part did not answer, or Cloudflare made it and timed out) is
     * looked for by its name and its value, the order's own random one: every TXT record of the name with that value
     * goes. {"found": "ours", "removed": bool, "why"}, or {"found": "gone" | "other" | "unknown" | "no_account"}.
     */
    static JSONObject remove(JSONObject a) {
        String zone = id(a.optString("zone")), name = challengeName(a.optString("name"));
        String record = a.optString("record"), value = a.optString("value");
        if (!record.isEmpty()) id(record);
        if (!AcmeOrder.challengeValue(value)) throw new IllegalArgumentException("not a challenge's value");
        CloudflareAccount x = account(a.optInt("account", 0));
        if (x == null) return new JSONObject().put("found", "no_account");
        RecordList l = cf.listRecords(x.apiToken, zone, name);
        if (!l.ok) return new JSONObject().put("found", "unknown");
        List<String> ours = new ArrayList<>();
        for (DnsRecord r : l.records) {
            boolean order = "TXT".equals(r.type) && name.equalsIgnoreCase(r.name)
                    && (value.equals(r.content) || ("\"" + value + "\"").equals(r.content));
            if (record.isEmpty()) {
                if (order && CloudflareManager.isCloudflareId(r.id)) ours.add(r.id);
            } else if (record.equals(r.id)) {
                if (!order) return new JSONObject().put("found", "other");
                ours.add(r.id);
            }
        }
        if (ours.isEmpty()) return new JSONObject().put("found", "gone");
        boolean removed = true;
        Object notRemoved = "";
        for (String id : ours) {
            CloudflareManager.RecordOp op = cf.deleteRecord(x.apiToken, zone, id);
            if (!op.success) {
                removed = false;
                notRemoved = why(op.reason);
            }
        }
        return new JSONObject().put("found", "ours").put("removed", removed).put("why", notRemoved);
    }

    /**
     * {"name"}: whether a new subdomain's zone is on one of the panel's accounts, and its parent's address records (to
     * copy) and its own (already there): the "New site" form's look-up. {"managed": false}, or {"managed": true,
     * "account", "label", "zoneName", "parentName", "parent": [records], "existing": [records]}, with "parentNotRead"
     * or "existingNotRead" true when that list could not be read; {"managed": false, "unknown": said} when no account
     * holds the zone and one could not be asked. Until 18/12/2026 an account that could not be asked was one without
     * the zone, and parent records not read were none: the form said the domain was not on Cloudflare, or that its
     * parent had no record.
     */
    static JSONObject parent(JSONObject a) {
        String name = names(new JSONArray().put(a.optString("name"))).get(0);
        if (name.split("\\.").length < 3) throw new IllegalArgumentException("not a subdomain");
        String parentName = name.substring(name.indexOf('.') + 1);
        List<CloudflareAccount> all = accounts.get();
        JSONObject failed = null;
        if (all != null) for (CloudflareAccount x : all) {
            if (x.apiToken == null || x.apiToken.isBlank()) continue;
            CloudflareManager.ZoneLookup zone = cf.findZone(x.apiToken, name);
            if (zone.failed) {
                if (failed == null) failed = said("server.vhost.dns.accountError", Map.of("account", label(x), "error", why(zone.reason)));
                continue;
            }
            if (!zone.found || !CloudflareManager.isCloudflareId(zone.zoneId)) continue;
            RecordList parentList = cf.listRecords(x.apiToken, zone.zoneId, parentName);
            RecordList existingList = cf.listRecords(x.apiToken, zone.zoneId, name);
            JSONObject out = new JSONObject().put("managed", true).put("account", x.id).put("label", label(x))
                    .put("zoneName", String.valueOf(zone.zoneName)).put("parentName", parentName)
                    .put("parent", records(parentList.ok ? SubdomainDns.addressRecords(parentList.records) : List.of()))
                    .put("existing", records(existingList.ok ? SubdomainDns.addressRecords(existingList.records) : List.of()));
            if (!parentList.ok) out.put("parentNotRead", true);
            if (!existingList.ok) out.put("existingNotRead", true);
            return out;
        }
        JSONObject none = new JSONObject().put("managed", false);
        return failed == null ? none : none.put("unknown", failed);
    }

    private static JSONArray records(List<DnsRecord> rs) {
        JSONArray out = new JSONArray();
        for (DnsRecord r : rs) out.put(new JSONObject().put("type", r.type).put("content", r.content).put("proxied", r.proxied));
        return out;
    }

    /**
     * {"name", "account", "sameIp", "custom"}: a new subdomain's records made (SubdomainDns.create): {"said": said} when
     * nothing could be asked, otherwise {"made": [records], "there": [records], "failed": [{"type", "why"}]}.
     */
    static JSONObject subdomain(JSONObject a) {
        String name = names(new JSONArray().put(a.optString("name"))).get(0);
        if (name.split("\\.").length < 3) throw new IllegalArgumentException("not a subdomain");
        CloudflareAccount x = account(a.optInt("account", 0));
        if (x == null) return new JSONObject().put("said", said("server.vhost.cf.noAccount"));
        CloudflareManager.ZoneLookup zone = cf.findZone(x.apiToken, name);
        if (!zone.found || !CloudflareManager.isCloudflareId(zone.zoneId))
            return new JSONObject().put("said", said("server.vhost.cf.noZone", Map.of("name", name)));
        return SubdomainDns.create(cf, x.apiToken, zone.zoneId, name, a.optBoolean("sameIp", true), a.optString("custom", ""));
    }

    /**
     * {"name", "addresses"}: a name that leads straight to this server (SubdomainDns.straight), in the first account that
     * holds its zone; {"said": said} when none does, or when one could not be asked.
     */
    static JSONObject straight(JSONObject a) {
        String name = names(new JSONArray().put(a.optString("name"))).get(0);
        JSONArray given = a.optJSONArray("addresses");
        List<String> addresses = new ArrayList<>();
        for (int i = 0; given != null && i < given.length() && i < 4; i++) addresses.add(given.optString(i, ""));
        if (addresses.isEmpty()) return new JSONObject().put("said", said("server.vhost.cf.badIp"));
        List<CloudflareAccount> all = accounts.get();
        JSONObject failed = null;
        if (all != null) for (CloudflareAccount x : all) {
            if (x.apiToken == null || x.apiToken.isBlank()) continue;
            CloudflareManager.ZoneLookup zone = cf.findZone(x.apiToken, name);
            if (zone.failed) {
                if (failed == null) failed = said("server.vhost.cf.error", Map.of("error", why(zone.reason)));
                continue;
            }
            if (zone.found && CloudflareManager.isCloudflareId(zone.zoneId)) return SubdomainDns.straight(cf, x.apiToken, zone.zoneId, name, addresses);
        }
        return new JSONObject().put("said", failed != null ? failed : said("server.vhost.cf.noZone", Map.of("name", name)));
    }

    // ===================== a site's records, for its deletion =====================

    private record AccountZone(CloudflareAccount account, String id, String name) {}

    /** An A, AAAA or CNAME record of one of the site's names, its zone, and whether it goes or stays and why. */
    private static final class Proposal {
        final AccountZone zone; final DnsRecord r; final Boolean pointsHere; final JSONObject note;
        boolean remove = true;
        JSONObject reason = null;

        Proposal(AccountZone zone, DnsRecord r, Boolean pointsHere, JSONObject note) {
            this.zone = zone; this.r = r; this.pointsHere = pointsHere; this.note = note;
        }

        void stay(JSONObject why) { remove = false; reason = why; }

        JSONObject json() {
            return new JSONObject().put("account", zone.account.id).put("label", label(zone.account))
                    .put("zone", zone.id).put("zoneName", zone.name)
                    .put("id", r.id).put("type", r.type).put("name", r.name).put("content", r.content)
                    .put("proxied", r.proxied).put("ttl", r.ttl)
                    .put("pointsHere", pointsHere == null ? JSONObject.NULL : pointsHere)
                    .put("note", note).put("remove", remove).put("reason", reason == null ? JSONObject.NULL : reason);
        }
    }

    /**
     * {"names"}: the A, AAAA and CNAME records of the site's names on every account, and for each the decision
     * (VirtualHost asks it before a deletion changes anything, and for its preview; the names another site serves it
     * leaves out itself, from the sites' files). {"accounts": n, "records": [...], "others": [{"name", "types"}],
     * "unmanaged": [names], "errors": [said], "addresses": [this machine's]}.
     */
    static JSONObject sitePlan(JSONObject a) {
        List<String> names = names(a.optJSONArray("names"));

        List<CloudflareAccount> usable = new ArrayList<>();
        List<CloudflareAccount> given = accounts.get();
        if (given != null) for (CloudflareAccount x : given)
            if (x != null && x.apiToken != null && !x.apiToken.isBlank()) usable.add(x);
        JSONArray records = new JSONArray(), otherKinds = new JSONArray(), errors = new JSONArray();
        List<String> unmanaged = new ArrayList<>();
        Set<InetAddress> local = localAddresses.get();
        JSONArray addresses = new JSONArray();
        for (InetAddress ad : local) addresses.put(text(ad));
        JSONObject out = new JSONObject().put("accounts", usable.size()).put("records", records)
                .put("others", otherKinds).put("unmanaged", unmanaged).put("errors", errors).put("addresses", addresses);
        if (usable.isEmpty() || names.isEmpty()) return out;

        List<AccountZone> zones = new ArrayList<>();
        boolean complete = true;
        for (CloudflareAccount x : usable) {
            CloudflareManager.ZoneList zl = cf.listZones(x.apiToken);
            if (!zl.ok) {
                errors.put(said("server.vhost.dns.accountError", Map.of("account", label(x), "error", why(zl.reason))));
                complete = false;
                continue;
            }
            for (CloudflareManager.Zone z : zl.zones) zones.add(new AccountZone(x, z.id, z.name));
        }
        Map<String, RecordList> cache = new HashMap<>();
        List<Proposal> proposals = new ArrayList<>();
        for (String name : names) {
            AccountZone z = zoneOf(name, zones);
            if (z == null) {
                if (complete) unmanaged.add(name);
                else errors.put(said("server.vhost.dns.unknownZone", Map.of("name", name)));
                continue;
            }
            RecordList rl = records(z, name, cache);
            if (!rl.ok) {
                errors.put(said("server.vhost.dns.nameError", Map.of("name", name, "error", why(rl.reason))));
                continue;
            }
            List<String> kinds = new ArrayList<>();
            for (DnsRecord r : rl.records) {
                if (!r.type.equals("A") && !r.type.equals("AAAA") && !r.type.equals("CNAME")) {
                    if (!kinds.contains(r.type)) kinds.add(r.type);
                    continue;
                }
                Boolean here = pointsHere(r, zones, cache, local, 0);
                proposals.add(new Proposal(z, r, here, note(r, here)));
            }
            if (!kinds.isEmpty()) otherKinds.put(new JSONObject().put("name", name).put("types", new JSONArray(kinds)));
        }
        decide(proposals, errors);
        for (Proposal p : proposals) records.put(p.json());
        out.put("unmanaged", new JSONArray(unmanaged));
        return out;
    }

    /** The zone containing the name: the longest one, in the first account that has it. */
    private static AccountZone zoneOf(String name, List<AccountZone> zones) {
        AccountZone choice = null;
        for (AccountZone z : zones) {
            if (!name.equals(z.name) && !name.endsWith("." + z.name)) continue;
            if (choice == null || z.name.length() > choice.name.length()) choice = z;
        }
        return choice;
    }

    private static RecordList records(AccountZone z, String name, Map<String, RecordList> cache) {
        return cache.computeIfAbsent(z.id + " " + name, k -> cf.listRecords(z.account.apiToken, z.id, name));
    }

    /**
     * What is really removed. Everything, except:
     *  - a record that leads to another server: the site may already have been moved there, and removing it would take
     *    it down;
     *  - a name that something else in the same zone depends on, which stays: the target of an MX (the mail), of a CNAME
     *    or of an SRV, or a name that an SPF authorizes with the "a" mechanism. Removing it would break whoever points to
     *    it. This also applies to the zone apex.
     * Whoever points to it is looked for among the records that stay: a CNAME of the site that goes away with it holds
     * nothing back. Every record that stays can hold back others, so this repeats until nothing changes any more.
     */
    private static void decide(List<Proposal> proposals, JSONArray errors) {
        for (Proposal p : proposals)
            if (Boolean.FALSE.equals(p.pointsHere))
                p.stay(p.r.type.equals("CNAME")
                        ? said("server.vhost.dns.cnameElsewhere", Map.of("target", p.r.content))
                        : said("server.vhost.dns.pointsElsewhere", Map.of("target", p.r.content)));

        // Every zone involved is read in full, only once.
        Map<String, List<DnsRecord>> zone = new LinkedHashMap<>();
        for (Proposal p : proposals) {
            if (!p.remove || zone.containsKey(p.zone.id)) continue;
            RecordList all = cf.listAllRecords(p.zone.account.apiToken, p.zone.id);
            if (all.ok) { zone.put(p.zone.id, all.records); continue; }
            errors.put(said("server.vhost.dns.zoneUnreadable", Map.of("zone", p.zone.name, "error", why(all.reason))));
            zone.put(p.zone.id, null);
        }
        for (Proposal p : proposals)
            if (p.remove && zone.get(p.zone.id) == null) p.stay(said("server.vhost.dns.uncheckedPointers"));

        boolean changed = true;
        while (changed) {
            changed = false;
            Set<String> leaving = new LinkedHashSet<>();
            for (Proposal p : proposals) if (p.remove) leaving.add(p.r.id);
            for (Map.Entry<String, List<DnsRecord>> z : zone.entrySet()) {
                if (z.getValue() == null) continue;
                Map<String, JSONObject> used = whoPointsAt(z.getValue(), leaving);
                for (Proposal p : proposals) {
                    if (!p.remove || !p.zone.id.equals(z.getKey())) continue;
                    JSONObject why = used.get(normalized(p.r.name));
                    if (why == null) continue;
                    // Who points to it, said in its turn: root translates it into the reason's value.
                    p.stay(said("server.vhost.dns.wouldBreak").put("reason", why));
                    changed = true;
                }
            }
        }
    }

    /**
     * Name -> who points to it (said), among the records of a zone that stay (the ones in "leaving" go away with the
     * site and do not count).
     */
    static Map<String, JSONObject> whoPointsAt(List<DnsRecord> zone, Set<String> leaving) {
        Map<String, JSONObject> used = new LinkedHashMap<>();
        for (DnsRecord x : zone) {
            if (leaving.contains(x.id)) continue;
            String name = normalized(x.name);
            switch (x.type) {
                case "MX" -> used.putIfAbsent(normalized(x.content), said("server.vhost.dns.mxPoints", Map.of("name", name)));
                case "CNAME" -> used.putIfAbsent(normalized(x.content), said("server.vhost.dns.cnameTarget", Map.of("name", name)));
                case "SRV" -> {
                    String[] parts = x.content.trim().split("\\s+");
                    used.putIfAbsent(normalized(parts[parts.length - 1]), said("server.vhost.dns.srvTarget", Map.of("name", name)));
                }
                case "TXT" -> {
                    // Cloudflare delivers the TXT sometimes in quotes, sometimes split into several strings, which are
                    // joined without spaces (RFC 7208 §3.3).
                    String t = x.content.replaceAll("\"\\s*\"", "").replace("\"", "").trim();
                    String[] terms = t.split("\\s+");
                    if (terms.length == 0 || !terms[0].equalsIgnoreCase("v=spf1")) break;
                    for (String m : terms) {
                        Matcher sa = SPF_A.matcher(m);
                        if (!sa.matches()) continue;
                        String domain = sa.group(1) == null ? name : normalized(sa.group(1));
                        used.putIfAbsent(domain, said("server.vhost.dns.spfA", Map.of("name", name)));
                    }
                }
                default -> { }
            }
        }
        return used;
    }

    // The "a" mechanism of an SPF (RFC 7208 §5.3): a, +a, ~a, a/24, a:domain, a:domain/24.
    private static final Pattern SPF_A = Pattern.compile("(?i)[+\\-~?]?a(?::([^/\\s]+))?(?:/\\d{1,3})?(?://\\d{1,3})?");

    static String normalized(String name) {
        String n = name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
        return n.endsWith(".") ? n.substring(0, n.length() - 1) : n;
    }

    /**
     * True if the record leads to this server, false if elsewhere, null if unknown. A CNAME is followed inside the zones
     * of the configured accounts, for a few steps.
     */
    private static Boolean pointsHere(DnsRecord r, List<AccountZone> zones, Map<String, RecordList> cache, Set<InetAddress> local, int steps) {
        if (r.type.equals("A") || r.type.equals("AAAA")) {
            InetAddress ad = TrustedProxy.address(r.content);
            if (ad == null) return null;
            if (local.contains(ad)) return true;
            // Behind a NAT the server does not see its own public address: then it is unknown.
            for (InetAddress l : local) if (isPublic(l)) return false;
            return null;
        }
        if (!r.type.equals("CNAME") || steps >= 4) return null;
        String dest = normalized(r.content);
        if (!PemTls.dnsName(dest)) return null;
        AccountZone z = zoneOf(dest, zones);
        if (z == null) return null;
        RecordList rl = records(z, dest, cache);
        if (!rl.ok) return null;
        boolean seen = false, unknown = false;
        for (DnsRecord x : rl.records) {
            if (!x.type.equals("A") && !x.type.equals("AAAA") && !x.type.equals("CNAME")) continue;
            seen = true;
            Boolean p = pointsHere(x, zones, cache, local, steps + 1);
            if (Boolean.TRUE.equals(p)) return true;
            if (p == null) unknown = true;
        }
        return seen && !unknown ? Boolean.FALSE : null;
    }

    private static JSONObject note(DnsRecord r, Boolean here) {
        Map<String, String> v = Map.of("target", r.content);
        if (r.type.equals("CNAME")) {
            if (here == null) return said("server.vhost.dns.aliasUnknown", v);
            return said(here ? "server.vhost.dns.aliasHere" : "server.vhost.dns.aliasNotHere", v);
        }
        if (here == null) return said("server.vhost.dns.unknownIfHere", v);
        return here ? said("server.vhost.dns.pointsHere") : said("server.vhost.dns.pointsTo", v);
    }

    /** False for an address of this machine, of a home or office network, or behind the provider's own NAT (100.64.0.0/10). */
    static boolean isPublic(InetAddress a) {
        if (a.isLoopbackAddress() || a.isLinkLocalAddress() || a.isSiteLocalAddress()
                || a.isAnyLocalAddress() || a.isMulticastAddress()) return false;
        byte[] b = a.getAddress();
        if (b.length == 4) return !((b[0] & 0xff) == 100 && (b[1] & 0xc0) == 64);  // 100.64.0.0/10
        return (b[0] & 0xfe) != 0xfc;                                                 // fc00::/7
    }

    static String text(InetAddress a) {
        String s = a.getHostAddress();
        int pct = s.indexOf('%');
        return pct < 0 ? s : s.substring(0, pct);
    }

    private static Set<InetAddress> interfaceAddresses() {
        Set<InetAddress> s = new LinkedHashSet<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces()))
                for (InetAddress a : Collections.list(ni.getInetAddresses()))
                    if (!a.isLoopbackAddress() && !a.isLinkLocalAddress() && !a.isAnyLocalAddress()) s.add(a);
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Interface addresses not read", e);
        }
        return s;
    }

    /**
     * {"records": [{"account", "zone", "id", "type", "name", "content"}]}: each removed, only when Cloudflare still shows
     * under its id that very record (its type, its name, its content): {"results": [{"ok", "why"}]}, in the same order.
     */
    static JSONObject siteRemove(JSONObject a) {
        JSONArray rs = a.optJSONArray("records");
        if (rs == null || rs.length() > MAX_ITEMS) throw new IllegalArgumentException("not a list of records");
        JSONArray results = new JSONArray();
        for (int i = 0; i < rs.length(); i++) {
            JSONObject r = rs.optJSONObject(i);
            if (r == null) throw new IllegalArgumentException("not a record");
            String zone = id(r.optString("zone")), record = id(r.optString("id")), type = r.optString("type");
            String name = names(new JSONArray().put(normalized(r.optString("name")))).get(0), content = r.optString("content");
            if (!type.equals("A") && !type.equals("AAAA") && !type.equals("CNAME")) throw new IllegalArgumentException("not a site's record");
            CloudflareAccount x = account(r.optInt("account", 0));
            if (x == null) {
                results.put(new JSONObject().put("ok", false).put("why", said("server.vhost.dns.accountGone")));
                continue;
            }
            RecordList l = cf.listRecords(x.apiToken, zone, name);
            if (!l.ok) {
                results.put(new JSONObject().put("ok", false).put("why", why(l.reason)));
                continue;
            }
            DnsRecord there = null;
            for (DnsRecord d : l.records) if (record.equals(d.id)) there = d;
            if (there == null) {
                results.put(new JSONObject().put("ok", false).put("why", said("server.vhost.dns.alreadyGone")));
                continue;
            }
            if (!type.equals(there.type) || !name.equals(normalized(there.name)) || !content.equals(there.content)) {
                results.put(new JSONObject().put("ok", false).put("why", said("server.vhost.dns.changedSince")));
                continue;
            }
            CloudflareManager.RecordOp op = cf.deleteRecord(x.apiToken, zone, record);
            results.put(new JSONObject().put("ok", op.success).put("why", op.success ? "" : why(op.reason)));
        }
        return new JSONObject().put("results", results);
    }

    // ===================== root's side =====================

    /** How root asks the work part; the tests answer in their own process ({@link #serve}). */
    public interface Work { JSONObject ask(JSONObject args, long seconds) throws IOException; }
    static volatile Work work = (args, seconds) -> WorkPart.call(CALL, args, seconds);

    /**
     * The work part (SITES-OUT-OF-ROOT.md stage 6c): its own pages (the "New site" form's look-up) ask here, where the
     * tokens are, and check the answer as root does (Cloudflare's words are someone else's). A question refused is said
     * as root's call says it: an IOException, its kind only.
     */
    public static void useWorkPart() {
        work = (args, seconds) -> {
            try {
                return new JSONObject(serve(new JSONObject(args.toString())).toString());
            } catch (RuntimeException e) {
                throw new IOException(CALL + ": refused (" + e.getClass().getSimpleName() + ")");
            }
        };
    }

    /** The work part's answer to a question, or IOException when it does not answer (or not with an object). */
    public static JSONObject ask(JSONObject args, long seconds) throws IOException {
        return work.ask(args, seconds);
    }

    /** Text from the work part (Cloudflare's reason, an account's label, a record) as it may be shown and kept: printable ASCII, 200 at most. Pure. */
    public static String plain(String s) {
        String t = s == null ? "" : s.strip().replaceAll("[^\\x20-\\x7E]", "?");
        return t.length() > 200 ? t.substring(0, 200) + "..." : t;
    }

    /**
     * What the work part said, as root shows it: only a key among the ones expected, each value made printable (a value
     * that is Cloudflare's reason, {@link #reason}, and an inner "reason" said, translated in their turn); null for
     * anything else, which the caller says as a wrong answer.
     */
    public static Translated said(Object s, Set<String> keys) {
        if (!(s instanceof JSONObject o)) return null;
        String key = o.optString("key", "");
        if (!keys.contains(key)) return null;
        JSONObject v = o.optJSONObject("values");
        Map<String, Object> values = new LinkedHashMap<>();
        if (v != null) for (String k : v.keySet()) {
            if (!k.matches("[a-z]{1,20}")) return null;
            Object value = v.opt(k);
            if (value instanceof String text) values.put(k, plain(text));
            else {
                Translated t = value instanceof JSONObject ? reason(value) : null;
                if (t == null) return null;
                values.put(k, t);
            }
        }
        Object inner = o.opt("reason");
        if (inner != null && inner != JSONObject.NULL) {
            Translated t = said(inner, keys);
            if (t == null) return null;
            values.put("reason", t);
        }
        return Translated.of(key, values);
    }

    /** The keys a reason of Cloudflare's may come with ({@link #why}): CloudflareManager's and the work part's own. */
    static final Set<String> REASON_KEYS;
    static {
        Set<String> k = new java.util.HashSet<>(CloudflareManager.KEYS);
        k.addAll(Set.of("server.vhost.dns.accountGone", "server.acme.why.noRecordId", "server.acme.why.notNameServer"));
        REASON_KEYS = Set.copyOf(k);
    }

    /**
     * A reason of Cloudflare's as the work part sent it ({@link #why}), in every language: its own words made printable,
     * or the panel's words (a key of {@link #REASON_KEYS}, each value printable) translated here, in the language of
     * whoever reads it; null for anything else.
     */
    public static Translated reason(Object v) {
        if (v instanceof String text) return Translated.words(plain(text));
        if (!(v instanceof JSONObject o) || o.has("reason")) return null;
        String key = o.optString("key", "");
        JSONObject values = o.optJSONObject("values");
        if (!REASON_KEYS.contains(key) || (o.has("values") && values == null)) return null;
        Map<String, String> plainValues = new LinkedHashMap<>();
        if (values != null) for (String k : values.keySet()) {
            if (!k.matches("[a-z]{1,20}") || !(values.opt(k) instanceof String text)) return null;
            plainValues.put(k, plain(text));
        }
        return Translated.of(key, plainValues);
    }

    /**
     * An address record's content as the work part gave it: an IPv4 address for an A, an IPv6 one for an AAAA, a host
     * name for a CNAME, nothing around it. Pure.
     */
    public static boolean addressContent(String type, String content) {
        if (content == null || !content.equals(content.strip())) return false;
        return switch (type == null ? "" : type) {
            case "A" -> TrustedProxy.address(content) instanceof java.net.Inet4Address;
            case "AAAA" -> TrustedProxy.address(content) instanceof java.net.Inet6Address;
            case "CNAME" -> hostName(content) != null;
            default -> false;
        };
    }

    /** A host name the work part gave: lowercase, without its final dot; null when it is not one. Pure. */
    public static String hostName(String s) {
        // Spaces at its edges: not a host name (refused, never cleaned: r4), as addressContent refuses them.
        if (s == null || !s.equals(s.strip())) return null;
        String n = normalized(s);
        return PemTls.dnsName(n) && n.length() <= 253 ? n : null;
    }
}
