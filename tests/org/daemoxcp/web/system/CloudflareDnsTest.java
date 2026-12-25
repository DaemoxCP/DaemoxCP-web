package org.daemoxcp.web.system;

import org.daemoxcp.web.cloudflare.CloudflareManager;
import org.daemoxcp.web.cloudflare.CloudflareManager.DnsRecord;
import org.daemoxcp.web.db.DatabaseManager.CloudflareAccount;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.i18n.Translated;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;

/**
 * Cloudflare out of root (SITES-OUT-OF-ROOT.md stage 6b): the work part holds the tokens and does every request to
 * Cloudflare and every question to the name servers (CloudflareDns.serve); root asks, and checks every value that comes
 * back. Here, in one process, with a fake Cloudflare that answers from memory (its address a closed port: nothing ever
 * reaches the real one) and a name server of the test's own on the loopback:
 * <ol>
 * <li>the work part's side: each operation, what it says, what it refuses, and never a token in an answer;</li>
 * <li>root's side of an order (AcmeDns) given the work part's lies, silences and half-done steps;</li>
 * <li>the "New site" form's look-up and a new subdomain's records, given lies;</li>
 * <li>the TXT questions in Java (JNDI) against a real DNS server: values, joined strings, NXDOMAIN, silence;</li>
 * <li>in the sources: root's classes hold no token and run no drill; the call registered in the work part;</li>
 * <li>an internal answer read up to its bound, never whole.</li>
 * </ol>
 * A site's deletion with the work part's lies is in VhostDeletionTest.
 */
public class CloudflareDnsTest {

    private static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK   " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static String id(int n) { return String.format("%032x", n); }

    /** The work part's answer as over its socket: JSON text both ways, an exception of its a 500. */
    static JSONObject overTheSocket(JSONObject args) throws IOException {
        try {
            return new JSONObject(CloudflareDns.serve(new JSONObject(args.toString())).toString());
        } catch (RuntimeException e) {
            throw new IOException(CloudflareDns.CALL + ": status 500");
        }
    }

    /** The work part's answer as text, as it leaves the work part; an exception's kind when it refuses. */
    static String overTheSocketText(JSONObject args) {
        try {
            return CloudflareDns.serve(new JSONObject(args.toString())).toString();
        } catch (RuntimeException e) {
            return e.getClass().getSimpleName();
        }
    }

    /** True when the work part refuses the question (an exception, a 500 for root). */
    static boolean refusedOutright(JSONObject args) {
        try {
            overTheSocket(args);
            return false;
        } catch (IOException e) {
            return true;
        }
    }

    // ---------- a fake Cloudflare ----------

    static final class FakeCloudflare extends CloudflareManager {
        /** Its address a closed port: whatever is not faked here fails at once, and never reaches Cloudflare. */
        FakeCloudflare() { super("http://127.0.0.1:9"); }

        final Map<String, List<Zone>> zones = new HashMap<>();             // token -> zones
        final Map<String, List<DnsRecord>> records = new HashMap<>();      // zone id -> records
        final Map<String, List<String>> nameServers = new HashMap<>();     // zone id -> name servers
        final Set<String> refusing = new HashSet<>();                      // tokens Cloudflare refuses
        /** Why a refused token is refused: Cloudflare's words, or the panel's when the test says so (a key and its values). */
        Reason refusal = Reason.words("Invalid API Token");
        /** Why a TXT record is not written. */
        Reason addRefusal = Reason.words("quota exceeded");
        /** Why a record is not deleted. */
        Reason deleteRefusal = Reason.words("rate limited");
        final List<String> deleted = new ArrayList<>();
        boolean addFails, deleteFails, listFails;
        /** The id Cloudflare answers for the next record written, when set (one not of its shape). */
        String addId;
        int nextId = 0x100;

        @Override public ZoneLookup findZone(String token, String domain) {
            if (refusing.contains(token)) return new ZoneLookup(false, null, null, refusal, true);
            String c = domain;
            while (c.contains(".")) {
                for (Zone z : zones.getOrDefault(token, List.of())) if (z.name.equals(c)) return new ZoneLookup(true, z.id, z.name, null);
                c = c.substring(c.indexOf('.') + 1);
            }
            return new ZoneLookup(false, null, null, Reason.words("no zone for " + domain));
        }
        @Override public ZoneList listZones(String token) {
            if (refusing.contains(token)) return new ZoneList(false, List.of(), Reason.words("Invalid API Token"));
            return new ZoneList(true, zones.getOrDefault(token, List.of()), null);
        }
        @Override public RecordList listRecords(String token, String zoneId, String name) {
            if (listFails || refusing.contains(token)) return new RecordList(false, List.of(), Reason.words("timeout"));
            List<DnsRecord> out = new ArrayList<>();
            for (DnsRecord r : records.getOrDefault(zoneId, List.of())) if (r.name.equalsIgnoreCase(name)) out.add(r);
            return new RecordList(true, out, null);
        }
        @Override public RecordList listAllRecords(String token, String zoneId) {
            if (listFails || refusing.contains(token)) return new RecordList(false, List.of(), Reason.words("timeout"));
            return new RecordList(true, new ArrayList<>(records.getOrDefault(zoneId, List.of())), null);
        }
        @Override public RecordOp deleteRecord(String token, String zoneId, String recordId) {
            if (deleteFails) return new RecordOp(false, null, deleteRefusal);
            deleted.add(recordId);
            records.getOrDefault(zoneId, new ArrayList<>()).removeIf(r -> r.id.equals(recordId));
            return new RecordOp(true, recordId, Reason.words("deleted"));
        }
        @Override public NameServers zoneNameServers(String token, String zoneId) {
            List<String> ns = nameServers.get(zoneId);
            return ns == null ? new NameServers(false, List.of(), Reason.words("no name servers")) : new NameServers(true, ns, null);
        }
        @Override public RecordOp addTxtRecord(String token, String zoneId, String name, String value, int ttl) {
            if (addFails) return new RecordOp(false, null, addRefusal);
            String rid = addId != null ? addId : id(nextId++);
            records.computeIfAbsent(zoneId, k -> new ArrayList<>()).add(new DnsRecord(rid, "TXT", name, value, false, ttl));
            return new RecordOp(true, rid, Reason.words("created"));
        }
        @Override public RecordOp createRecord(String token, String zoneId, String type, String name, String content, boolean proxied, int ttl) {
            String rid = id(nextId++);
            records.computeIfAbsent(zoneId, k -> new ArrayList<>()).add(new DnsRecord(rid, type, name, content, proxied, ttl));
            return new RecordOp(true, rid, Reason.words("created"));
        }

        long txt(String zoneId, String name, String value) {
            return records.getOrDefault(zoneId, List.of()).stream()
                    .filter(r -> r.type.equals("TXT") && r.name.equals(name) && r.content.equals(value)).count();
        }
    }

    static final String Z1 = id(0xA1), Z2 = id(0xA2), Z3 = id(0xA3);
    static final String SECRET = "SeCrEtToKeN";
    static FakeCloudflare cf;
    static List<CloudflareAccount> accounts;
    static Map<String, String> settings;

    static CloudflareAccount account(int id, String label, String token) {
        CloudflareAccount a = new CloudflareAccount();
        a.id = id; a.label = label; a.apiToken = token;
        return a;
    }

    /** A fresh Cloudflare: example.org in account 1; shop.example.org and other.net in account 2. */
    static void fresh() {
        cf = new FakeCloudflare();
        cf.zones.put("t1-" + SECRET, List.of(new CloudflareManager.Zone(Z1, "example.org")));
        cf.zones.put("t2-" + SECRET, List.of(new CloudflareManager.Zone(Z2, "shop.example.org"), new CloudflareManager.Zone(Z3, "other.net")));
        cf.nameServers.put(Z1, List.of("ns1.test", "ns2.test"));
        cf.nameServers.put(Z2, List.of("ns3.test"));
        accounts = new ArrayList<>(List.of(account(1, "Main", "t1-" + SECRET), account(2, "Shop", "t2-" + SECRET)));
        CloudflareDns.cf = cf;
        CloudflareDns.accounts = () -> accounts;
        CloudflareDns.localAddresses = () -> Set.of(InetAddress.ofLiteral("203.0.113.5"));
        CloudflareDns.txt = (server, port, name) -> dns.getOrDefault(server + " " + name, List.of());
        dns.clear();
        CloudflareDns.work = (a, s) -> overTheSocket(a);
        settings = new HashMap<>();
        SitePhp.settings = new SitePhp.Settings() {
            @Override public String get(String k) { return settings.getOrDefault(k, ""); }
            @Override public void set(String k, String v) { settings.put(k, v); }
        };
    }

    /** What the fake name servers answer: "server name" -> values. */
    static final Map<String, List<String>> dns = new ConcurrentHashMap<>();

    static String en(String key) { return I18n.tr(key); }
    static String en(String key, Map<String, ?> values) { return I18n.tr(key, values); }

    static String saidKey(JSONObject answer, String field) {
        JSONObject s = answer.optJSONObject(field);
        return s == null ? "" : s.optString("key");
    }

    static String value(String c) {
        // A challenge's value: 43 characters of base64url.
        return (c + "0123456789abcdefghijklmnopqrstuvwxyzABCDEFG").substring(0, 43);
    }

    public static void main(String[] args) throws Exception {
        I18n.setProcessLanguage("en");
        SitePhp.Settings keepSettings = SitePhp.settings;
        try {
            workSide();
            orders();
            newSite();
            jndi();
            sources();
            bounded();
        } finally {
            SitePhp.settings = keepSettings;
        }
        System.out.println("\n" + (failed == 0 ? "ALL GREEN" : failed + " CHECKS FAILED"));
        if (failed > 0) System.exit(1);
    }

    // ===================== 1. the work part's side =====================

    static void workSide() throws Exception {
        System.out.println("\n== 1. The work part's side (CloudflareDns.serve) ==");
        fresh();
        List<String> answers = new ArrayList<>();

        JSONObject z = overTheSocket(new JSONObject().put("op", "zones").put("names", new JSONArray(List.of("www.shop.example.org", "example.org"))));
        answers.add(z.toString());
        JSONObject www = z.getJSONObject("zones").getJSONObject("www.shop.example.org"), apex = z.getJSONObject("zones").getJSONObject("example.org");
        check("zones: the most specific zone of each name, with its account's number and label (" + z + ")",
                www.getInt("account") == 2 && www.getString("label").equals("Shop") && www.getString("zone").equals(Z2)
                        && www.getString("zoneName").equals("shop.example.org")
                        && apex.getInt("account") == 1 && apex.getString("zone").equals(Z1) && apex.getString("zoneName").equals("example.org"));
        // Account 1 holds example.org too: www.shop.example.org is in both, shop.example.org is longer.
        cf.zones.put("t1-" + SECRET, List.of(new CloudflareManager.Zone(Z1, "example.org")));
        z = overTheSocket(new JSONObject().put("op", "zones").put("names", new JSONArray(List.of("www.shop.example.org"))));
        check("  a name in two accounts' zones: the longer zone's account", z.getJSONObject("zones").getJSONObject("www.shop.example.org").getInt("account") == 2);
        z = overTheSocket(new JSONObject().put("op", "zones").put("names", new JSONArray(List.of("x.nowhere.test"))));
        answers.add(z.toString());
        check("  a name no account holds: refused, said with its key and the name", saidKey(z, "refused").equals("server.acme.noZone")
                && z.getJSONObject("refused").getJSONObject("values").getString("name").equals("x.nowhere.test"));
        cf.refusing.add("t2-" + SECRET);
        z = overTheSocket(new JSONObject().put("op", "zones").put("names", new JSONArray(List.of("www.shop.example.org"))));
        check("  the account of the longer zone refusing: the other account's zone is used, a renewal does not wait for it (" + z + ")",
                z.getJSONObject("zones").getJSONObject("www.shop.example.org").getInt("account") == 1
                        && z.getJSONObject("zones").getJSONObject("www.shop.example.org").getString("zoneName").equals("example.org"));
        z = overTheSocket(new JSONObject().put("op", "zones").put("names", new JSONArray(List.of("x.nowhere.test"))));
        answers.add(z.toString());
        check("  a name no other account holds, its account refusing: said, with the account's label and Cloudflare's reason, not as no zone (" + z + ")",
                saidKey(z, "refused").equals("server.acme.cfFailed")
                        && z.getJSONObject("refused").getJSONObject("values").getString("account").equals("Shop")
                        && z.getJSONObject("refused").getJSONObject("values").getString("why").equals("Invalid API Token"));
        z = overTheSocket(new JSONObject().put("op", "zones").put("names", new JSONArray(List.of("example.org"))));
        check("  a zone found in another account is used even so", z.getJSONObject("zones").getJSONObject("example.org").getInt("account") == 1);
        // Cloudflare's reason in the panel's own words travels as its key and values, root translating it in the language
        // of whoever reads it: never text the work part made in its own language. Until 06/12/2026 it was: an English page
        // read "Errore: ..." (the work part's language), and an Italian one would have read "gi?" for "già" (root lets
        // only printable ASCII through from the work part).
        cf.refusal = CloudflareManager.Reason.of("server.cfw.error", Map.of("kind", "SSLHandshakeException"));
        JSONObject zones = new JSONObject().put("op", "zones").put("names", new JSONArray(List.of("x.nowhere.test")));
        String inItalian = I18n.inLanguage("it", () -> overTheSocketText(zones)), inEnglish = I18n.inLanguage("en", () -> overTheSocketText(zones));
        check("  the work part's answer the same whatever its own language (" + inItalian + ")", inItalian.equals(inEnglish));
        JSONObject keyed = new JSONObject(inEnglish).getJSONObject("refused");
        JSONObject keyedWhy = keyed.getJSONObject("values").optJSONObject("why");
        check("  Cloudflare's reason in the panel's words: its key and values, nothing translated",
                keyedWhy != null && keyedWhy.optString("key").equals("server.cfw.error")
                        && keyedWhy.getJSONObject("values").getString("kind").equals("SSLHandshakeException"));
        Translated read = CloudflareDns.said(keyed, Set.of("server.acme.cfFailed"));
        check("  root translates it for each reader, in English and in Italian (" + (read == null ? null : read.in("it")) + ")",
                read != null && read.in("en").contains("(account Shop: " + I18n.t("en", "server.cfw.error", Map.of("kind", "SSLHandshakeException")) + ")")
                        && read.in("it").contains("(account Shop: " + I18n.t("it", "server.cfw.error", Map.of("kind", "SSLHandshakeException")) + ")")
                        && read.in("en").contains("(account Shop: Cloudflare could not be reached (SSLHandshakeException)"));
        cf.refusal = CloudflareManager.Reason.words("Invalid API Token");
        cf.refusing.clear();
        cf.addFails = true;
        cf.addRefusal = CloudflareManager.Reason.of("server.cfw.exists", Map.of("type", "TXT", "name", AcmeOrder.PREFIX + "example.org", "content", "x"));
        JSONObject exists = overTheSocket(new JSONObject().put("op", "add").put("account", 1).put("zone", Z1)
                .put("name", AcmeOrder.PREFIX + "example.org").put("value", value("accent")));
        cf.addFails = false;
        cf.addRefusal = CloudflareManager.Reason.words("quota exceeded");
        Translated accented = exists.optJSONObject("refused") == null ? null : CloudflareDns.said(exists.get("refused"), Set.of("server.acme.why.cfNotWritten"));
        check("  in Italian, the panel's words with their accents (" + (accented == null ? null : accented.in("it")) + ")",
                accented != null && accented.in("it").contains(I18n.t("it", "server.cfw.exists", Map.of("type", "TXT", "name", AcmeOrder.PREFIX + "example.org", "content", "x")))
                        && accented.in("it").contains("\u00e0")
                        && accented.in("en").contains("A TXT record already exists for "));
        // What root takes as a reason: Cloudflare's words (made printable), or one of the reasons' keys with values that
        // are text; nothing else.
        Translated words = CloudflareDns.reason("busy\u0000<b>");
        check("  a reason in Cloudflare's own words: the same in each language, made printable",
                words != null && words.in("it").equals("busy?<b>") && words.in("en").equals("busy?<b>"));
        Translated keyedValues = CloudflareDns.reason(new JSONObject().put("key", "server.cfw.error").put("values", new JSONObject().put("kind", "a\u0007b " + "x".repeat(300))));
        check("  a reason in the panel's words: its values made printable and bounded too",
                keyedValues != null && keyedValues.in("en").equals(I18n.t("en", "server.cfw.error", Map.of("kind", ("a?b " + "x".repeat(300)).substring(0, 200) + "..."))));
        check("  a reason with a key that is not a reason's (" + "server.acme.noAccount" + "), a value not text, a value's name not one, values not an object, a reason inside: not taken",
                CloudflareDns.reason(new JSONObject().put("key", "server.acme.noAccount")) == null
                        && CloudflareDns.reason(new JSONObject().put("key", "server.cfw.error").put("values", new JSONObject().put("kind", 5))) == null
                        && CloudflareDns.reason(new JSONObject().put("key", "server.cfw.error").put("values", new JSONObject().put("Kind", "x"))) == null
                        && CloudflareDns.reason(new JSONObject().put("key", "server.cfw.error").put("values", "x")) == null
                        && CloudflareDns.reason(new JSONObject().put("key", "server.cfw.unknown").put("reason", new JSONObject().put("key", "server.cfw.unknown"))) == null
                        && CloudflareDns.reason(5) == null && CloudflareDns.reason(null) == null);
        boolean unknownKey;
        try {
            CloudflareManager.Reason.of("server.acme.noAccount");
            unknownKey = true;
        } catch (IllegalArgumentException e) {
            unknownKey = false;
        }
        check("  CloudflareManager makes no reason of a key that is not one of its own (root would take it for a wrong answer)", !unknownKey);
        Translated gone = CloudflareDns.reason(new JSONObject().put("key", "server.vhost.dns.accountGone"));
        check("  the work part's own reasons translated too (" + (gone == null ? null : gone.in("it")) + ")",
                gone != null && gone.in("it").equals(I18n.t("it", "server.vhost.dns.accountGone")) && gone.in("en").equals(I18n.t("en", "server.vhost.dns.accountGone")));
        check("  a refusal whose value is not a reason's: a wrong answer", CloudflareDns.said(new JSONObject().put("key", "server.acme.cfFailed")
                .put("values", new JSONObject().put("why", new JSONObject().put("key", "server.acme.noAccount"))), Set.of("server.acme.cfFailed")) == null);
        cf.refusing.add("t2-" + SECRET);
        cf.refusing.clear();
        // A zone whose id has not Cloudflare's shape (Cloudflare's answer, or whoever answers in its place): never taken,
        // the other account's zone used; with no other, no zone.
        cf.zones.put("t2-" + SECRET, List.of(new CloudflareManager.Zone("../" + Z2, "shop.example.org"), new CloudflareManager.Zone(Z3, "other.net")));
        z = overTheSocket(new JSONObject().put("op", "zones").put("names", new JSONArray(List.of("www.shop.example.org"))));
        JSONObject badId = z.optJSONObject("zones") == null ? null : z.getJSONObject("zones").optJSONObject("www.shop.example.org");
        check("  a zone with an id not of Cloudflare's shape: not taken, the other account's zone used (" + z + ")",
                badId != null && badId.optInt("account") == 1 && badId.optString("zone").equals(Z1));
        cf.zones.put("t1-" + SECRET, List.of());
        z = overTheSocket(new JSONObject().put("op", "zones").put("names", new JSONArray(List.of("www.shop.example.org"))));
        check("  and with no other account holding it: no zone (" + z + ")", saidKey(z, "refused").equals("server.acme.noZone"));
        cf.zones.put("t1-" + SECRET, List.of(new CloudflareManager.Zone(Z1, "example.org")));
        cf.zones.put("t2-" + SECRET, List.of(new CloudflareManager.Zone(Z2, "shop.example.org"), new CloudflareManager.Zone(Z3, "other.net")));
        accounts.add(0, account(7, "", " "));
        check("  an account without a token is not one", overTheSocket(new JSONObject().put("op", "zones").put("names", new JSONArray(List.of("example.org"))))
                .getJSONObject("zones").getJSONObject("example.org").getInt("account") == 1);
        int before7 = cf.records.getOrDefault(Z1, List.of()).size();
        JSONObject blank = overTheSocket(new JSONObject().put("op", "add").put("account", 7).put("zone", Z1)
                .put("name", AcmeOrder.PREFIX + "example.org").put("value", value("blank")));
        check("  nor for writing: an add with it refused as no longer the panel's, nothing written (" + blank + ")",
                saidKey(blank, "refused").equals("server.acme.why.cfNotWritten")
                        && saidKey(blank.getJSONObject("refused").getJSONObject("values"), "why").equals("server.vhost.dns.accountGone")
                        && cf.records.getOrDefault(Z1, List.of()).size() == before7);
        List<CloudflareAccount> keep = accounts;
        accounts = new ArrayList<>(List.of(account(7, "", "")));
        z = overTheSocket(new JSONObject().put("op", "zones").put("names", new JSONArray(List.of("example.org"))));
        check("  no account with a token: said", saidKey(z, "refused").equals("server.acme.noAccount"));
        accounts = keep;
        accounts.remove(0);
        check("  refused outright: no list, a name with a space, a path, a name too long, more than " + CloudflareDns.MAX_ITEMS + " names, an operation it does not know",
                refusedOutright(new JSONObject().put("op", "zones"))
                        && refusedOutright(new JSONObject().put("op", "zones").put("names", new JSONArray(List.of("a b.example.org"))))
                        && refusedOutright(new JSONObject().put("op", "zones").put("names", new JSONArray(List.of("../etc"))))
                        && refusedOutright(new JSONObject().put("op", "zones").put("names", new JSONArray(List.of("a".repeat(63) + "." + "b".repeat(63) + "." + "c".repeat(63) + "." + "d".repeat(63) + ".org"))))
                        && refusedOutright(new JSONObject().put("op", "zones").put("names", new JSONArray(java.util.Collections.nCopies(CloudflareDns.MAX_ITEMS + 1, "example.org"))))
                        && refusedOutright(new JSONObject().put("op", "drop_zone")) && refusedOutright(new JSONObject()));

        // add
        String n1 = AcmeOrder.PREFIX + "example.org", v1 = value("v1");
        JSONObject added = overTheSocket(new JSONObject().put("op", "add").put("account", 1).put("zone", Z1).put("name", n1).put("value", v1));
        answers.add(added.toString());
        check("add: the order's TXT record written, its id given (" + added + ")", CloudflareManager.isCloudflareId(added.optString("record"))
                && cf.txt(Z1, n1, v1) == 1 && added.length() == 1);
        JSONObject noAccount = overTheSocket(new JSONObject().put("op", "add").put("account", 9).put("zone", Z1).put("name", n1).put("value", v1));
        check("  an account no longer the panel's: refused, said", saidKey(noAccount, "refused").equals("server.acme.why.cfNotWritten"));
        cf.addFails = true;
        JSONObject quota = overTheSocket(new JSONObject().put("op", "add").put("account", 1).put("zone", Z1).put("name", n1).put("value", value("v2")));
        cf.addFails = false;
        check("  Cloudflare refusing: said with Cloudflare's words", saidKey(quota, "refused").equals("server.acme.why.cfNotWritten")
                && quota.getJSONObject("refused").getJSONObject("values").getString("why").equals("quota exceeded"));
        cf.addId = "../" + id(0x999);
        JSONObject badRecord = overTheSocket(new JSONObject().put("op", "add").put("account", 1).put("zone", Z1).put("name", n1).put("value", value("v3")));
        cf.addId = null;
        List<DnsRecord> inZ1 = cf.records.get(Z1);
        inZ1.remove(inZ1.size() - 1);
        check("  Cloudflare's answer with a record's id not of its shape: refused, no id given (" + badRecord + ")",
                saidKey(badRecord, "refused").equals("server.acme.why.cfNotWritten") && !badRecord.has("record")
                && saidKey(badRecord.getJSONObject("refused").getJSONObject("values"), "why").equals("server.acme.why.noRecordId"));
        check("  refused outright: a name not a challenge's (one that only starts like it too), a value not one, a zone not an id",
                refusedOutright(new JSONObject().put("op", "add").put("account", 1).put("zone", Z1).put("name", "example.org").put("value", v1))
                        && refusedOutright(new JSONObject().put("op", "add").put("account", 1).put("zone", Z1).put("name", "_acme-challenge-example.org").put("value", v1))
                        && cf.txt(Z1, "_acme-challenge-example.org", v1) == 0
                        && refusedOutright(new JSONObject().put("op", "add").put("account", 1).put("zone", Z1).put("name", n1).put("value", "short"))
                        && refusedOutright(new JSONObject().put("op", "add").put("account", 1).put("zone", Z1).put("name", n1).put("value", v1.substring(1) + "+"))
                        && refusedOutright(new JSONObject().put("op", "add").put("account", 1).put("zone", "../zones").put("name", n1).put("value", v1)));

        // visible
        JSONObject rec = new JSONObject().put("account", 1).put("zone", Z1).put("zoneName", "example.org").put("name", n1).put("value", v1);
        dns.put("ns1.test " + n1, List.of(v1));
        dns.put("ns2.test " + n1, List.of("another", v1));
        JSONObject seen = overTheSocket(new JSONObject().put("op", "visible").put("records", new JSONArray().put(rec)).put("seconds", 2).put("every", 1));
        check("visible: every name server of the zone answers with the value: {}", seen.isEmpty());
        dns.put("ns2.test " + n1, List.of("another"));
        long t0 = System.nanoTime();
        JSONObject late = overTheSocket(new JSONObject().put("op", "visible").put("records", new JSONArray().put(rec)).put("seconds", 2).put("every", 1));
        long took = Duration.ofNanos(System.nanoTime() - t0).toMillis();
        check("  one name server without it after the seconds given: said, which name and which server (" + late + ", " + took + " ms)",
                saidKey(late, "refused").equals("server.acme.why.nsNoAnswer")
                        && late.getJSONObject("refused").getJSONObject("values").getString("server").equals("ns2.test")
                        && late.getJSONObject("refused").getJSONObject("values").getString("name").equals(n1)
                        && late.getJSONObject("refused").getJSONObject("values").getString("seconds").equals("2")
                        && took >= 1900 && took < 6000);
        AtomicInteger asked = new AtomicInteger();
        CloudflareDns.txt = (server, port, name) -> server.equals("ns2.test") && asked.incrementAndGet() < 3 ? null : List.of(v1);
        JSONObject meanwhile = overTheSocket(new JSONObject().put("op", "visible").put("records", new JSONArray().put(rec)).put("seconds", 10).put("every", 1));
        check("  a name server that does not answer at first, then does: {} (asked " + asked.get() + " times)", meanwhile.isEmpty() && asked.get() >= 3);
        CloudflareDns.txt = (server, port, name) -> dns.getOrDefault(server + " " + name, List.of());
        cf.nameServers.remove(Z1);
        JSONObject noNs = overTheSocket(new JSONObject().put("op", "visible").put("records", new JSONArray().put(rec)).put("seconds", 1).put("every", 1));
        check("  Cloudflare not saying the zone's name servers: said", saidKey(noNs, "refused").equals("server.acme.why.nsUnknown"));
        cf.nameServers.put(Z1, List.of("ns1.test", "bad name"));
        JSONObject badNs = overTheSocket(new JSONObject().put("op", "visible").put("records", new JSONArray().put(rec)).put("seconds", 1).put("every", 1));
        check("  a name server's name that is not one: said, never asked", saidKey(badNs, "refused").equals("server.acme.why.nsUnknown")
                && saidKey(badNs.getJSONObject("refused").getJSONObject("values"), "why").equals("server.acme.why.notNameServer"));
        cf.nameServers.put(Z1, List.of("ns1.test", "ns2.test"));
        // Every name server answering at once: a bound not kept is an answer, never a wait of 901 seconds.
        AtomicInteger askedAtAll = new AtomicInteger();
        CloudflareDns.txt = (server, port, name) -> { askedAtAll.incrementAndGet(); return List.of(v1); };
        check("  refused outright, no name server asked: no records, a wait of 0 or over 900 seconds, asked more often than every second or less than every minute, a zone name not one",
                refusedOutright(new JSONObject().put("op", "visible").put("records", new JSONArray()).put("seconds", 1).put("every", 1))
                        && refusedOutright(new JSONObject().put("op", "visible").put("records", new JSONArray().put(rec)).put("seconds", 0).put("every", 1))
                        && refusedOutright(new JSONObject().put("op", "visible").put("records", new JSONArray().put(rec)).put("seconds", 901).put("every", 1))
                        && refusedOutright(new JSONObject().put("op", "visible").put("records", new JSONArray().put(rec)).put("seconds", 5).put("every", 0))
                        && refusedOutright(new JSONObject().put("op", "visible").put("records", new JSONArray().put(rec)).put("seconds", 5).put("every", 61))
                        && refusedOutright(new JSONObject().put("op", "visible").put("records", new JSONArray().put(new JSONObject(rec.toString()).put("zoneName", "a b"))).put("seconds", 5).put("every", 1))
                        && askedAtAll.get() == 0);
        CloudflareDns.txt = (server, port, name) -> dns.getOrDefault(server + " " + name, List.of());

        // remove
        String rid = added.getString("record");
        JSONObject r = overTheSocket(new JSONObject().put("op", "remove").put("account", 1).put("zone", Z1).put("record", rid).put("name", n1).put("value", v1));
        check("remove by id: the order's record, removed (" + r + ")", r.getString("found").equals("ours") && r.getBoolean("removed")
                && cf.deleted.contains(rid) && cf.txt(Z1, n1, v1) == 0);
        r = overTheSocket(new JSONObject().put("op", "remove").put("account", 1).put("zone", Z1).put("record", rid).put("name", n1).put("value", v1));
        check("  again: gone", r.getString("found").equals("gone"));
        cf.records.computeIfAbsent(Z1, k -> new ArrayList<>()).add(new DnsRecord(id(0x300), "TXT", n1, value("someone else's"), false, 60));
        r = overTheSocket(new JSONObject().put("op", "remove").put("account", 1).put("zone", Z1).put("record", id(0x300)).put("name", n1).put("value", v1));
        check("  an id that holds another value: \"other\", left alone", r.getString("found").equals("other") && !cf.deleted.contains(id(0x300)));
        cf.records.computeIfAbsent(Z1, k -> new ArrayList<>()).add(new DnsRecord(id(0x301), "TXT", n1, v1, false, 60));
        cf.records.computeIfAbsent(Z1, k -> new ArrayList<>()).add(new DnsRecord(id(0x302), "TXT", n1, "\"" + v1 + "\"", false, 60));
        cf.records.computeIfAbsent(Z1, k -> new ArrayList<>()).add(new DnsRecord(id(0x303), "TXT", "x." + n1.substring(AcmeOrder.PREFIX.length()), v1, false, 60));
        r = overTheSocket(new JSONObject().put("op", "remove").put("account", 1).put("zone", Z1).put("record", "").put("name", n1).put("value", v1));
        check("  no id (it never came back): every TXT record of the name with the order's value, quoted or not, removed; the others left (" + r + ")",
                r.getString("found").equals("ours") && r.getBoolean("removed") && cf.deleted.contains(id(0x301)) && cf.deleted.contains(id(0x302))
                        && !cf.deleted.contains(id(0x300)) && !cf.deleted.contains(id(0x303)));
        cf.listFails = true;
        r = overTheSocket(new JSONObject().put("op", "remove").put("account", 1).put("zone", Z1).put("record", "").put("name", n1).put("value", v1));
        cf.listFails = false;
        check("  Cloudflare not listing the name's records: \"unknown\", nothing else", r.getString("found").equals("unknown") && r.length() == 1);
        cf.records.computeIfAbsent(Z1, k -> new ArrayList<>()).add(new DnsRecord(id(0x304), "TXT", n1, v1, false, 60));
        cf.deleteFails = true;
        r = overTheSocket(new JSONObject().put("op", "remove").put("account", 1).put("zone", Z1).put("record", id(0x304)).put("name", n1).put("value", v1));
        cf.deleteFails = false;
        check("  Cloudflare refusing the deletion: ours, not removed, with Cloudflare's words", r.getString("found").equals("ours")
                && !r.getBoolean("removed") && r.getString("why").equals("rate limited"));
        // The work part in Italian: a reason of the panel's own travels as its key and values, and root says it in its language.
        cf.deleteFails = true;
        cf.deleteRefusal = CloudflareManager.Reason.of("server.cfw.error", Map.of("kind", "SocketTimeoutException"));
        JSONObject removalAsked = new JSONObject().put("op", "remove").put("account", 1).put("zone", Z1).put("record", id(0x304)).put("name", n1).put("value", v1);
        String unreachedText = I18n.inLanguage("it", () -> overTheSocketText(removalAsked));
        cf.deleteFails = false;
        cf.deleteRefusal = CloudflareManager.Reason.words("rate limited");
        JSONObject unreachedRemoval = new JSONObject(unreachedText);
        Translated unreachedWhy = CloudflareDns.reason(unreachedRemoval.opt("why"));
        check("  a deletion that never got Cloudflare's answer: its key and values, never the work part's text in its own language;"
                        + " root says it in each language (" + unreachedText + ")",
                !unreachedRemoval.getBoolean("removed") && unreachedRemoval.optJSONObject("why") != null
                        && unreachedRemoval.getJSONObject("why").optString("key").equals("server.cfw.error")
                        && unreachedWhy != null
                        && unreachedWhy.in("en").equals(I18n.t("en", "server.cfw.error", Map.of("kind", "SocketTimeoutException")))
                        && unreachedWhy.in("it").equals(I18n.t("it", "server.cfw.error", Map.of("kind", "SocketTimeoutException"))));
        r = overTheSocket(new JSONObject().put("op", "remove").put("account", 9).put("zone", Z1).put("record", id(0x304)).put("name", n1).put("value", v1));
        check("  an account no longer the panel's: no_account", r.getString("found").equals("no_account"));
        check("  refused outright: an id not one, a value not one",
                refusedOutright(new JSONObject().put("op", "remove").put("account", 1).put("zone", Z1).put("record", "1 OR 1").put("name", n1).put("value", v1))
                        && refusedOutright(new JSONObject().put("op", "remove").put("account", 1).put("zone", Z1).put("record", id(0x304)).put("name", n1).put("value", "x")));

        // parent
        cf.records.computeIfAbsent(Z1, k -> new ArrayList<>()).add(new DnsRecord(id(0x400), "A", "example.org", "203.0.113.5", true, 1));
        cf.records.computeIfAbsent(Z1, k -> new ArrayList<>()).add(new DnsRecord(id(0x401), "AAAA", "example.org", "2001:db8::5", false, 1));
        cf.records.computeIfAbsent(Z1, k -> new ArrayList<>()).add(new DnsRecord(id(0x402), "MX", "example.org", "mail.example.org", false, 1));
        cf.records.computeIfAbsent(Z1, k -> new ArrayList<>()).add(new DnsRecord(id(0x403), "A", "blog.example.org", "198.51.100.9", true, 1));
        JSONObject p = overTheSocket(new JSONObject().put("op", "parent").put("name", "blog.example.org"));
        answers.add(p.toString());
        check("parent: the zone's account and label, the parent's address records (no MX), the name's own (" + p + ")",
                p.getBoolean("managed") && p.getInt("account") == 1 && p.getString("label").equals("Main") && p.getString("zoneName").equals("example.org")
                        && p.getString("parentName").equals("example.org") && p.getJSONArray("parent").length() == 2
                        && p.getJSONArray("existing").length() == 1 && p.getJSONArray("existing").getJSONObject(0).getString("content").equals("198.51.100.9"));
        check("  a name in no account's zone: not managed", overTheSocket(new JSONObject().put("op", "parent").put("name", "a.b.nowhere.test")).toString().equals("{\"managed\":false}"));
        check("  refused outright: not a subdomain", refusedOutright(new JSONObject().put("op", "parent").put("name", "example.org")));
        // What is not read is never "nothing" (DaemoxCP Mail's pull request 354).
        cf.refusing.add("t2-" + SECRET);
        JSONObject unknown = overTheSocket(new JSONObject().put("op", "parent").put("name", "a.b.nowhere.test"));
        cf.refusing.clear();
        check("  an account that could not be asked, no other holding the zone: not managed, and why (" + unknown + "), never just not managed",
                !unknown.optBoolean("managed", true) && unknown.optJSONObject("unknown") != null
                        && "server.vhost.dns.accountError".equals(unknown.optJSONObject("unknown").optString("key"))
                        && unknown.optJSONObject("unknown").optJSONObject("values") != null
                        && unknown.optJSONObject("unknown").optJSONObject("values").optString("account").contains("Shop"));
        cf.refusing.add("t2-" + SECRET);
        JSONObject heldElsewhere = overTheSocket(new JSONObject().put("op", "parent").put("name", "blog.example.org"));
        cf.refusing.clear();
        check("  the zone found in another account: managed, whatever the other said", heldElsewhere.getBoolean("managed") && !heldElsewhere.has("unknown"));
        cf.listFails = true;
        JSONObject parentUnread = overTheSocket(new JSONObject().put("op", "parent").put("name", "blog.example.org"));
        cf.listFails = false;
        check("  the parent's records not read: said (parentNotRead), never \"no record on the parent\" alone (" + parentUnread + ")",
                parentUnread.getBoolean("managed") && parentUnread.optBoolean("parentNotRead") && parentUnread.optBoolean("existingNotRead"));
        java.util.function.Supplier<List<CloudflareAccount>> keepAccounts = CloudflareDns.accounts;
        CloudflareDns.accounts = () -> { throw new IllegalStateException("the Cloudflare accounts could not be read"); };
        check("  the accounts not read (the database): refused (a 500), never no account", refusedOutright(new JSONObject().put("op", "parent").put("name", "blog.example.org"))
                && refusedOutright(new JSONObject().put("op", "site_plan").put("names", new JSONArray().put("example.org"))));
        CloudflareDns.accounts = keepAccounts;

        // subdomain
        JSONObject s = overTheSocket(new JSONObject().put("op", "subdomain").put("name", "new.example.org").put("account", 1).put("sameIp", true).put("custom", ""));
        answers.add(s.toString());
        check("subdomain: the parent's A and AAAA made for it (" + s + ")", s.getJSONArray("made").length() == 2
                && cf.records.get(Z1).stream().filter(x -> x.name.equals("new.example.org")).count() == 2);
        check("  an account no longer the panel's: said", saidKey(overTheSocket(new JSONObject().put("op", "subdomain").put("name", "new2.example.org")
                .put("account", 9).put("sameIp", true).put("custom", "")), "said").equals("server.vhost.cf.noAccount"));
        check("  a name outside the account's zones: said", saidKey(overTheSocket(new JSONObject().put("op", "subdomain").put("name", "new.other.net")
                .put("account", 1).put("sameIp", true).put("custom", "")), "said").equals("server.vhost.cf.noZone"));
        cf.zones.put("t1-" + SECRET, List.of(new CloudflareManager.Zone("../" + Z1, "example.org")));
        JSONObject badZone = overTheSocket(new JSONObject().put("op", "subdomain").put("name", "new3.example.org").put("account", 1).put("sameIp", true).put("custom", ""));
        cf.zones.put("t1-" + SECRET, List.of(new CloudflareManager.Zone(Z1, "example.org")));
        check("  its zone's id not one Cloudflare gives: said as no zone, nothing written (" + badZone + ")", saidKey(badZone, "said").equals("server.vhost.cf.noZone")
                && cf.records.values().stream().flatMap(List::stream).noneMatch(x -> x.name.equals("new3.example.org")));

        // straight: a name that leads to this server without the proxy (the sites' FTP server)
        java.util.function.BiFunction<String, List<String>, JSONObject> straight = (name, at) -> new JSONObject(overTheSocketText(new JSONObject().put("op", "straight").put("name", name).put("addresses", new JSONArray(at))));
        java.util.function.Function<String, List<DnsRecord>> of = name -> cf.records.values().stream().flatMap(List::stream).filter(x -> x.name.equals(name)).toList();
        // Public ones, because the examples' addresses are refused as not public; the Cloudflare of here is a false one.
        List<String> at = List.of("9.9.9.10", "2620:FE::10");
        check("straight: the examples' own addresses are not public ones: said", saidKey(straight.apply("ftp.example.org", List.of("198.51.100.7")), "said").equals("server.vhost.cf.badIp"));
        JSONObject f = straight.apply("ftp.example.org", at);
        answers.add(f.toString());
        check("straight: one record for each address, never through the proxy (" + f + ")", f.optJSONArray("made") != null && f.getJSONArray("made").length() == 2
                && of.apply("ftp.example.org").size() == 2 && of.apply("ftp.example.org").stream().noneMatch(x -> x.proxied)
                && of.apply("ftp.example.org").stream().anyMatch(x -> x.type.equals("AAAA") && x.content.equals(at.get(1).toLowerCase(java.util.Locale.ROOT))));
        f = straight.apply("ftp.example.org", at);
        check("  again: nothing to make, nothing in the way", f.getJSONArray("made").isEmpty() && f.getJSONArray("there").isEmpty() && f.getJSONArray("failed").isEmpty()
                && of.apply("ftp.example.org").size() == 2);
        cf.records.get(Z1).add(new DnsRecord(id(0x480), "A", "files.example.org", at.get(0), true, 1));
        f = straight.apply("files.example.org", List.of(at.get(0)));
        check("  the same address through the proxy: in the way, said, left as it is", f.getJSONArray("made").isEmpty() && f.getJSONArray("there").length() == 1
                && of.apply("files.example.org").size() == 1 && of.apply("files.example.org").get(0).proxied);
        check("  an address that is not one: said, nothing written", saidKey(straight.apply("ftp2.example.org", List.of(at.get(0), "10.0.0.1")), "said").equals("server.vhost.cf.badIp")
                && saidKey(straight.apply("ftp2.example.org", List.of("a.example")), "said").equals("server.vhost.cf.badIp")
                && saidKey(straight.apply("ftp2.example.org", List.of()), "said").equals("server.vhost.cf.badIp") && of.apply("ftp2.example.org").isEmpty());
        check("  a name in no account's zone: said", saidKey(straight.apply("ftp.nowhere.test", List.of(at.get(0))), "said").equals("server.vhost.cf.noZone"));
        cf.refusing.add("t1-" + SECRET);
        check("  an account that could not be asked: its error said, never \"no zone\"", saidKey(straight.apply("ftp3.example.org", List.of(at.get(0))), "said").equals("server.vhost.cf.error"));
        cf.refusing.clear();
        check("  a name that is not one: refused outright", refusedOutright(new JSONObject().put("op", "straight").put("name", "a;b").put("addresses", new JSONArray(at))));

        // site_remove
        cf.records.computeIfAbsent(Z2, k -> new ArrayList<>()).add(new DnsRecord(id(0x500), "A", "www.shop.example.org", "203.0.113.5", true, 1));
        JSONObject one = new JSONObject().put("account", 2).put("zone", Z2).put("id", id(0x500)).put("type", "A").put("name", "www.shop.example.org").put("content", "203.0.113.5");
        JSONObject changed = new JSONObject(one.toString()).put("content", "203.0.113.6");
        JSONObject res = overTheSocket(new JSONObject().put("op", "site_remove").put("records", new JSONArray().put(changed)));
        check("site_remove: the record changed since the plan: not removed, said", saidKey(res.getJSONArray("results").getJSONObject(0), "why").equals("server.vhost.dns.changedSince")
                && !cf.deleted.contains(id(0x500)));
        cf.records.get(Z2).add(0, new DnsRecord(id(0x501), "A", "www.shop.example.org", "203.0.113.6", true, 1));
        res = overTheSocket(new JSONObject().put("op", "site_remove").put("records", new JSONArray().put(changed)));
        cf.records.get(Z2).removeIf(x -> x.id.equals(id(0x501)));
        check("  another record of the name holding the plan's value, listed first: the id's own compared, neither removed",
                saidKey(res.getJSONArray("results").getJSONObject(0), "why").equals("server.vhost.dns.changedSince")
                        && !cf.deleted.contains(id(0x500)) && !cf.deleted.contains(id(0x501)));
        res = overTheSocket(new JSONObject().put("op", "site_remove").put("records", new JSONArray().put(new JSONObject(one.toString()).put("type", "AAAA").put("content", "2001:db8::1"))));
        check("  another type under the id: not removed", !res.getJSONArray("results").getJSONObject(0).getBoolean("ok") && !cf.deleted.contains(id(0x500)));
        res = overTheSocket(new JSONObject().put("op", "site_remove").put("records", new JSONArray().put(new JSONObject(one.toString()).put("account", 9))));
        check("  the account gone: said", saidKey(res.getJSONArray("results").getJSONObject(0), "why").equals("server.vhost.dns.accountGone"));
        cf.listFails = true;
        res = overTheSocket(new JSONObject().put("op", "site_remove").put("records", new JSONArray().put(one)));
        cf.listFails = false;
        check("  Cloudflare not listing: not removed, Cloudflare's words", res.getJSONArray("results").getJSONObject(0).getString("why").equals("timeout"));
        res = overTheSocket(new JSONObject().put("op", "site_remove").put("records", new JSONArray().put(new JSONObject(one.toString()).put("name", "WWW.Shop.Example.org."))));
        check("  the very record: removed (its name as written by anyone)", res.getJSONArray("results").getJSONObject(0).getBoolean("ok") && cf.deleted.contains(id(0x500)));
        res = overTheSocket(new JSONObject().put("op", "site_remove").put("records", new JSONArray().put(one)));
        check("  again: already gone, said", saidKey(res.getJSONArray("results").getJSONObject(0), "why").equals("server.vhost.dns.alreadyGone"));
        check("  refused outright: a TXT, an MX, an id not one, a name not one",
                refusedOutright(new JSONObject().put("op", "site_remove").put("records", new JSONArray().put(new JSONObject(one.toString()).put("type", "TXT"))))
                        && refusedOutright(new JSONObject().put("op", "site_remove").put("records", new JSONArray().put(new JSONObject(one.toString()).put("type", "MX"))))
                        && refusedOutright(new JSONObject().put("op", "site_remove").put("records", new JSONArray().put(new JSONObject(one.toString()).put("id", "../x"))))
                        && refusedOutright(new JSONObject().put("op", "site_remove").put("records", new JSONArray().put(new JSONObject(one.toString()).put("name", "a;b")))));

        check("text from the work part as root may show and keep it: printable ASCII, 200 characters at most",
                CloudflareDns.plain("x".repeat(500)).equals("x".repeat(200) + "...") && CloudflareDns.plain("x".repeat(200)).equals("x".repeat(200))
                        && CloudflareDns.plain(" a\u00e9b\n ").equals("a?b") && CloudflareDns.plain(null).isEmpty());
        String at253 = "a".repeat(63) + "." + "b".repeat(63) + "." + "c".repeat(63) + "." + "d".repeat(61);
        check("a host name from the work part: " + at253.length() + " characters taken, one more refused, capitals and the final dot dropped",
                at253.equals(CloudflareDns.hostName(at253)) && CloudflareDns.hostName(at253 + "e") == null
                        && "example.org".equals(CloudflareDns.hostName("Example.ORG."))
                        && CloudflareDns.hostName(" example.org") == null && CloudflareDns.hostName("example.org\t") == null);

        JSONObject plan = overTheSocket(new JSONObject().put("op", "site_plan").put("names", new JSONArray(List.of("blog.example.org", "www.shop.example.org"))));
        answers.add(plan.toString());
        check("site_plan: the shape root reads (" + plan.keySet() + ")", plan.keySet().equals(Set.of("accounts", "records", "others", "unmanaged", "errors", "addresses")));
        check("  refused outright: a name not one", refusedOutright(new JSONObject().put("op", "site_plan").put("names", new JSONArray(List.of("blog example.org")))));

        boolean noToken = true;
        for (String a : answers) if (a.contains(SECRET)) noToken = false;
        check("no answer of the work part carries a token", noToken);
    }

    // ===================== 2. root's side of an order =====================

    /** The work part answering with what f makes of its honest answer. */
    static void lie(UnaryOperator<JSONObject> f) {
        CloudflareDns.work = (a, s) -> f.apply(overTheSocket(a));
    }

    /**
     * The zone root's side takes for this name, or null when it refuses the answer: a check that expects a zone then
     * fails as a check, instead of the refusal ending the test.
     */
    static AcmeDns.Zone zoneOrNull(List<String> names, String name) {
        try {
            return AcmeDns.zones(names).get(name);
        } catch (AcmeDns.Refused e) {
            return null;
        }
    }

    /** The order refused with this English text. */
    static boolean refusedWith(Runnable step, String english) {
        try {
            step.run();
            return false;
        } catch (AcmeDns.Refused e) {
            return e.why.english().equals(english);
        }
    }

    static void orders() throws Exception {
        System.out.println("\n== 2. Root's side of an order (AcmeDns), given the work part's lies ==");
        fresh();
        List<String> names = List.of("www.shop.example.org");
        Map<String, AcmeDns.Zone> zones = AcmeDns.zones(names);
        check("the honest answer: the zone, its account as a number, its label", zones.get("www.shop.example.org")
                .equals(new AcmeDns.Zone(2, "Shop", Z2, "shop.example.org")));
        String bad = en("server.work.badAnswer");
        Map<String, UnaryOperator<JSONObject>> lies = new LinkedHashMap<>();
        lies.put("a zone that does not hold the name", a -> { a.getJSONObject("zones").getJSONObject("www.shop.example.org").put("zoneName", "example.com"); return a; });
        lies.put("a zone that only ends like it", a -> { a.getJSONObject("zones").getJSONObject("www.shop.example.org").put("zoneName", "op.example.org"); return a; });
        lies.put("an account as text", a -> { a.getJSONObject("zones").getJSONObject("www.shop.example.org").put("account", "2"); return a; });
        lies.put("account 0", a -> { a.getJSONObject("zones").getJSONObject("www.shop.example.org").put("account", 0); return a; });
        lies.put("a zone id not one", a -> { a.getJSONObject("zones").getJSONObject("www.shop.example.org").put("zone", "../../zones"); return a; });
        lies.put("the name missing", a -> new JSONObject().put("zones", new JSONObject().put("other.example.org", a.getJSONObject("zones").getJSONObject("www.shop.example.org"))));
        lies.put("a name more", a -> { a.getJSONObject("zones").put("x.example.org", a.getJSONObject("zones").getJSONObject("www.shop.example.org")); return a; });
        lies.put("no zones at all", a -> new JSONObject());
        lies.put("a refusal with a key it does not expect", a -> new JSONObject().put("refused", new JSONObject().put("key", "server.admin.deleted")));
        lies.put("a refusal whose value's name is not one", a -> new JSONObject().put("refused", new JSONObject().put("key", "server.acme.noZone")
                .put("values", new JSONObject().put("Name", "x"))));
        lies.put("a refusal that is text", a -> new JSONObject().put("refused", "<b>no</b>"));
        for (Map.Entry<String, UnaryOperator<JSONObject>> l : lies.entrySet()) {
            lie(l.getValue());
            check("  zones, " + l.getKey() + ": a wrong answer, said as such", refusedWith(() -> AcmeDns.zones(names), bad));
        }
        lie(a -> new JSONObject().put("refused", new JSONObject().put("key", "server.acme.noZone").put("values", new JSONObject().put("name", "x\u0007<b>.org"))));
        check("  a refusal it expects: its words, each value made printable", refusedWith(() -> AcmeDns.zones(names),
                en("server.acme.noZone", Map.of("name", "x?<b>.org"))));
        lie(a -> { a.getJSONObject("zones").getJSONObject("www.shop.example.org").put("zoneName", "SHOP.Example.ORG."); return a; });
        check("  the zone's name in capitals, with its final dot: the same name, taken lowercase and without the dot",
                new AcmeDns.Zone(2, "Shop", Z2, "shop.example.org").equals(zoneOrNull(names, "www.shop.example.org")));
        lie(a -> { a.getJSONObject("zones").getJSONObject("www.shop.example.org").put("zoneName", " shop.example.org"); return a; });
        check("  the zone's name with a space at its edge: a wrong answer, said as such (refused, never cleaned)",
                refusedWith(() -> AcmeDns.zones(names), bad));
        // Each refusal the work part may give an order (AcmeDns.SAID): its words, never a wrong answer.
        for (String key : List.of("server.acme.noAccount", "server.acme.cfFailed", "server.acme.noZone", "server.acme.why.cfNotWritten",
                "server.acme.why.nsUnknown", "server.acme.why.interrupted", "server.acme.why.nsNoAnswer")) {
            Map<String, String> values = Map.of("name", "x.example.org", "account", "Shop", "why", "Invalid API Token", "zone", "example.org");
            lie(a -> new JSONObject().put("refused", CloudflareDns.said(key, values)));
            check("  the refusal " + key + ": its words", refusedWith(() -> AcmeDns.zones(names), en(key, values)));
        }
        lie(a -> { a.getJSONObject("zones").getJSONObject("www.shop.example.org").put("label", "Shop\u001b[31m"); return a; });
        AcmeDns.Zone labelled = zoneOrNull(names, "www.shop.example.org");
        check("  an account's label: made printable", labelled != null && labelled.accountLabel().equals("Shop?[31m"));
        CloudflareDns.work = (a, s) -> { throw new IOException("closed"); };
        check("  no answer: said as such", refusedWith(() -> AcmeDns.zones(names), en("server.work.noAnswer")));

        // place: each record remembered before it is asked, removed when anything goes wrong.
        fresh();
        zones = AcmeDns.zones(List.of("example.org", "www.shop.example.org"));
        Map<String, AcmeDns.Zone> zs = zones;
        String va = value("a"), vb = value("b");
        List<AcmeOrder.Txt> txt = List.of(new AcmeOrder.Txt(AcmeOrder.PREFIX + "example.org", va), new AcmeOrder.Txt(AcmeOrder.PREFIX + "www.shop.example.org", vb));
        List<String> log = new ArrayList<>();
        List<AcmeDns.Placed> placed = AcmeDns.place(txt, zs, log::add);
        check("place: both written, each remembered with its id", placed.size() == 2 && AcmeDns.pending().size() == 2
                && AcmeDns.pending().stream().allMatch(x -> CloudflareManager.isCloudflareId(x.recordId()))
                && cf.txt(Z1, txt.get(0).name(), va) == 1 && cf.txt(Z2, txt.get(1).name(), vb) == 1);
        AcmeDns.remove(placed, log::add);
        check("  removed: at Cloudflare and from what is remembered", AcmeDns.pending().isEmpty() && cf.txt(Z1, txt.get(0).name(), va) == 0 && cf.txt(Z2, txt.get(1).name(), vb) == 0);

        // The second add refused by Cloudflare: the first removed too, nothing remembered.
        lie(a -> {
            if (a.has("record") && cf.txt(Z2, txt.get(1).name(), vb) == 1) {
                cf.records.get(Z2).removeIf(x -> x.content.equals(vb));
                return new JSONObject().put("refused", CloudflareDns.said("server.acme.why.cfNotWritten", Map.of("name", txt.get(1).name(), "why", "quota")));
            }
            return a;
        });
        check("  the second refused: said with its words", refusedWith(() -> AcmeDns.place(txt, zs, log::add),
                en("server.acme.why.cfNotWritten", Map.of("name", txt.get(1).name(), "why", "quota"))));
        check("  the first removed too, nothing left remembered nor at Cloudflare", AcmeDns.pending().isEmpty() && cf.txt(Z1, txt.get(0).name(), va) == 0);

        // Cloudflare made it, the work part's answer lost: the order said not answered, its record found by its value and removed.
        fresh();
        CloudflareDns.work = (a, s) -> {
            JSONObject honest = overTheSocket(a);
            if (a.optString("op").equals("add")) throw new IOException("timed out");
            return honest;
        };
        check("an add whose answer is lost: said as not answered", refusedWith(() -> AcmeDns.place(txt.subList(0, 1), zs, log::add), en("server.work.noAnswer")));
        check("  the record Cloudflare made all the same: found by its value and removed; nothing remembered",
                cf.txt(Z1, txt.get(0).name(), va) == 0 && AcmeDns.pending().isEmpty());

        // And when the removal is not answered either: remembered without its id, removed at the next start.
        fresh();
        CloudflareDns.work = (a, s) -> {
            if (a.optString("op").equals("add")) {
                overTheSocket(a);
                throw new IOException("timed out");
            }
            if (a.optString("op").equals("remove")) throw new IOException("closed");
            return overTheSocket(a);
        };
        log.clear();
        check("neither the add nor its removal answered: said", refusedWith(() -> AcmeDns.place(txt.subList(0, 1), zs, log::add), en("server.work.noAnswer")));
        List<AcmeDns.Placed> left = AcmeDns.pending();
        check("  remembered, without its id, for the next start; the log says it was not removed (" + log + ")", left.size() == 1
                && left.get(0).recordId().isEmpty() && left.get(0).value().equals(va) && cf.txt(Z1, txt.get(0).name(), va) == 1
                && log.stream().anyMatch(x -> x.contains("NOT removed (the panel's work part did not answer)")));
        CloudflareDns.work = (a, s) -> overTheSocket(a);
        AcmeDns.removeLeftovers(log::add);
        check("  the next start removes it by its value, and forgets it", AcmeDns.pending().isEmpty() && cf.txt(Z1, txt.get(0).name(), va) == 0);

        // What is remembered, read back checked as the panel writes it: an entry of another shape is left out, never sent on.
        fresh();
        JSONObject kept = new JSONObject().put("account", 1).put("zone", Z1).put("record", id(0x700)).put("name", AcmeOrder.PREFIX + "example.org")
                .put("value", value("k"));
        Map<String, UnaryOperator<JSONObject>> stored = new LinkedHashMap<>();
        stored.put("a zone id not one", e -> e.put("zone", "../zones"));
        stored.put("a record id not one", e -> e.put("record", "../../dns_records"));
        stored.put("a name without the order's prefix", e -> e.put("name", "example.org"));
        stored.put("a name not a host name", e -> e.put("name", AcmeOrder.PREFIX + "a b.org"));
        stored.put("a value not a challenge's", e -> e.put("value", "x"));
        for (Map.Entry<String, UnaryOperator<JSONObject>> e : stored.entrySet()) {
            settings.put(AcmeDns.PENDING, new JSONArray().put(kept).put(e.getValue().apply(new JSONObject(kept.toString()))).toString());
            List<AcmeDns.Placed> read = AcmeDns.pending();
            check("remembered, " + e.getKey() + ": left out, the other read", read.size() == 1 && read.get(0).recordId().equals(id(0x700)));
        }
        settings.put(AcmeDns.PENDING, new JSONArray().put(kept).put(new JSONObject(kept.toString()).put("record", "")).toString());
        check("  one remembered before Cloudflare gave its id (empty): read, to be removed by its value", AcmeDns.pending().size() == 2);

        // An id that is not one: the record removed by its value, the order refused.
        fresh();
        lie(a -> a.has("record") ? new JSONObject().put("record", "1 OR 1") : a);
        check("an add answered with an id that is not one: a wrong answer", refusedWith(() -> AcmeDns.place(txt.subList(0, 1), zs, log::add), bad));
        check("  the record removed by its value, nothing remembered", cf.txt(Z1, txt.get(0).name(), va) == 0 && AcmeDns.pending().isEmpty());

        // visible
        fresh();
        List<AcmeDns.Placed> here = AcmeDns.place(txt.subList(0, 1), zs, log::add);
        Duration keepWait = AcmeDns.waitFor, keepEvery = AcmeDns.every;
        AcmeDns.waitFor = Duration.ofSeconds(1);
        AcmeDns.every = Duration.ofSeconds(1);
        try {
            dns.put("ns1.test " + txt.get(0).name(), List.of(va));
            dns.put("ns2.test " + txt.get(0).name(), List.of(va));
            check("visible: every name server answers: null", AcmeDns.visible(here, zs, log::add) == null);
            dns.remove("ns2.test " + txt.get(0).name());
            Translated why = AcmeDns.visible(here, zs, log::add);
            check("  one does not: its words (" + (why == null ? null : why.english()) + ")", why != null
                    && why.english().equals(en("server.acme.why.nsNoAnswer", Map.of("seconds", "1", "name", txt.get(0).name(), "server", "ns2.test"))));
            lie(a -> new JSONObject().put("refused", new JSONObject().put("key", "server.vhost.dns.deleted")));
            check("  a refusal with a key not an order's: a wrong answer", AcmeDns.visible(here, zs, log::add).english().equals(bad));
            lie(a -> new JSONObject().put("refused", CloudflareDns.said("server.acme.why.nsUnknown", Map.of("zone", "z", "why", "w"))).put("seen", true));
            check("  a refusal with something more: a wrong answer", AcmeDns.visible(here, zs, log::add).english().equals(bad));
            CloudflareDns.work = (a, s) -> { throw new IOException("closed"); };
            check("  no answer: said as such", AcmeDns.visible(here, zs, log::add).english().equals(en("server.work.noAnswer")));
            long[] waited = new long[1];
            CloudflareDns.work = (a, s) -> { waited[0] = s; return new JSONObject(); };
            AcmeDns.visible(here, zs, log::add);
            check("  root waits for the name servers' seconds and a step more (" + waited[0] + ")", waited[0] == 1 + AcmeDns.STEP_SECONDS);
        } finally {
            AcmeDns.waitFor = keepWait;
            AcmeDns.every = keepEvery;
        }

        // remove: what is not an answer keeps the record remembered.
        for (String found : new String[] { "unknown", "", "removed", "OURS" }) {
            lie(a -> new JSONObject().put("found", found));
            AcmeDns.remove(here, log::add);
            check("remove answered \"found\": \"" + found + "\": still remembered", AcmeDns.pending().size() == 1);
        }
        lie(a -> new JSONObject().put("found", "ours").put("removed", "true").put("why", "x"));
        AcmeDns.remove(here, log::add);
        check("  \"removed\" as text: not taken for removed, still remembered", AcmeDns.pending().size() == 1);
        log.clear();
        lie(a -> new JSONObject().put("found", "ours").put("removed", false).put("why", "busy\u0000\n<script>"));
        AcmeDns.remove(here, log::add);
        check("  not removed: Cloudflare's words made printable in the log, still remembered (" + log + ")", AcmeDns.pending().size() == 1
                && log.stream().anyMatch(x -> x.contains("NOT removed (busy??<script>)")));
        CloudflareDns.work = (a, s) -> overTheSocket(a);
        AcmeDns.remove(here, log::add);
        check("  honest: removed, forgotten", AcmeDns.pending().isEmpty() && cf.txt(Z1, txt.get(0).name(), va) == 0);
    }

    // ===================== 3. a new site =====================

    static Object call(Class<?> c, String method, Class<?>[] types, Object... args) throws Exception {
        Method m = c.getDeclaredMethod(method, types);
        m.setAccessible(true);
        try {
            return m.invoke(null, args);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof Exception x) throw x;
            throw e;
        }
    }

    static String subdomain(JSONObject req, String fqdn) throws Exception {
        return (String) call(org.daemoxcp.web.system.SiteMaking.class, "maybeCreateCloudflareRecord",
                new Class<?>[] { JSONObject.class, String.class }, req, fqdn);
    }

    static JSONObject parent(String name) throws Exception {
        return (JSONObject) call(org.daemoxcp.web.handlers.vhost.VhostParentCertificates.class, "parentAtCloudflare",
                new Class<?>[] { String.class }, name);
    }

    static void newSite() throws Exception {
        System.out.println("\n== 3. A new site: the form's look-up and its subdomain's records, given lies ==");
        fresh();
        cf.records.computeIfAbsent(Z1, k -> new ArrayList<>()).add(new DnsRecord(id(0x600), "A", "example.org", "203.0.113.5", true, 1));
        cf.records.computeIfAbsent(Z1, k -> new ArrayList<>()).add(new DnsRecord(id(0x601), "AAAA", "example.org", "2001:db8::5", false, 1));
        cf.records.computeIfAbsent(Z1, k -> new ArrayList<>()).add(new DnsRecord(id(0x602), "CNAME", "old.example.org", "example.org", true, 1));
        JSONObject req = new JSONObject().put("cfAutoDns", true).put("cfAccountId", 1).put("cfSameIp", true);
        String made = subdomain(req, "new.example.org");
        check("the subdomain's records made, said record by record (" + made + ")", made.contains("A new.example.org → 203.0.113.5 (proxied)")
                && made.contains("AAAA new.example.org → 2001:db8::5 (DNS only)"));
        String badText = en("server.work.badAnswer");
        Map<String, JSONObject> lies = new LinkedHashMap<>();
        lies.put("a content with a space", new JSONObject().put("made", new JSONArray().put(new JSONObject().put("type", "A").put("content", "203.0.113.5 ").put("proxied", true))).put("there", new JSONArray()).put("failed", new JSONArray()));
        lies.put("an A with an IPv6 address", new JSONObject().put("made", new JSONArray().put(new JSONObject().put("type", "A").put("content", "2001:db8::5").put("proxied", true))).put("there", new JSONArray()).put("failed", new JSONArray()));
        lies.put("a TXT", new JSONObject().put("made", new JSONArray().put(new JSONObject().put("type", "TXT").put("content", "x").put("proxied", true))).put("there", new JSONArray()).put("failed", new JSONArray()));
        lies.put("proxied as text", new JSONObject().put("made", new JSONArray().put(new JSONObject().put("type", "A").put("content", "203.0.113.5").put("proxied", "yes"))).put("there", new JSONArray()).put("failed", new JSONArray()));
        String over253 = "a".repeat(63) + "." + "b".repeat(63) + "." + "c".repeat(63) + "." + "d".repeat(62) + ".org";
        lies.put("a CNAME to a name of " + over253.length() + " characters", new JSONObject().put("made", new JSONArray().put(new JSONObject().put("type", "CNAME").put("content", over253).put("proxied", true))).put("there", new JSONArray()).put("failed", new JSONArray()));
        lies.put("a CNAME to a name not one", new JSONObject().put("made", new JSONArray().put(new JSONObject().put("type", "CNAME").put("content", "<img src=x>").put("proxied", true))).put("there", new JSONArray()).put("failed", new JSONArray()));
        lies.put("a record already there of a type not one", new JSONObject().put("made", new JSONArray()).put("there", new JSONArray().put(new JSONObject().put("type", "<img src=x>").put("content", "203.0.113.9"))).put("failed", new JSONArray()));
        lies.put("a failure of a type not a subdomain's", new JSONObject().put("made", new JSONArray()).put("there", new JSONArray()).put("failed", new JSONArray().put(new JSONObject().put("type", "TXT").put("why", "x"))));
        JSONArray tooMany = new JSONArray();
        for (int i = 0; i <= CloudflareDns.MAX_ITEMS; i++) tooMany.put(new JSONObject().put("type", "A").put("content", "203.0.113.5").put("proxied", true));
        lies.put("more than " + CloudflareDns.MAX_ITEMS + " records", new JSONObject().put("made", tooMany).put("there", new JSONArray()).put("failed", new JSONArray()));
        lies.put("the lists missing", new JSONObject().put("made", new JSONArray()));
        lies.put("something said with a key not its", new JSONObject().put("said", new JSONObject().put("key", "server.acme.noZone")));
        for (Map.Entry<String, JSONObject> l : lies.entrySet()) {
            CloudflareDns.work = (a, s) -> new JSONObject(l.getValue().toString());
            String m = subdomain(req, "new.example.org");
            check("  " + l.getKey() + ": a wrong answer, nothing of it shown (" + m + ")", m.equals(badText));
        }
        CloudflareDns.work = (a, s) -> new JSONObject().put("made", new JSONArray())
                .put("there", new JSONArray().put(new JSONObject().put("type", "A").put("content", "203.0.113.9\u0007<b>")))
                .put("failed", new JSONArray().put(new JSONObject().put("type", "AAAA").put("why", "quota\u001b[31m")));
        String notDone = subdomain(req, "new.example.org");
        check("  a record already there and a failure: each said, the work part's words made printable (" + notDone + ")", notDone.equals("Cloudflare: "
                + en("server.cfw.exists", Map.of("type", "A", "name", "new.example.org", "content", "203.0.113.9?<b>")) + "; AAAA: quota?[31m"));
        CloudflareDns.work = (a, s) -> new JSONObject().put("said", CloudflareDns.said("server.vhost.cf.noZone", Map.of("name", "new.example.org\u0007")));
        check("  said with a key of its: its words, made printable", subdomain(req, "new.example.org").equals(en("server.vhost.cf.noZone", Map.of("name", "new.example.org?"))));
        CloudflareDns.work = (a, s) -> { throw new IOException("closed"); };
        check("  no answer: said as such", subdomain(req, "new.example.org").equals(en("server.vhost.cf.error", Map.of("error", en("server.work.noAnswer")))));
        CloudflareDns.work = (a, s) -> { throw new IllegalStateException("/home/panel/secret path"); };
        String broken = subdomain(req, "new.example.org");
        check("  an exception: its kind only, never its text (" + broken + ")", broken.equals(en("server.vhost.cf.error", Map.of("error", "IllegalStateException"))));
        int[] asks = new int[1];
        CloudflareDns.work = (a, s) -> { asks[0]++; return overTheSocket(a); };
        check("  not asked: automatic DNS off, no account, not a subdomain", subdomain(new JSONObject().put("cfAccountId", 1), "x.example.org") == null
                && subdomain(new JSONObject().put("cfAutoDns", true), "x.example.org") == null
                && subdomain(new JSONObject(req.toString()), "example.org") == null && asks[0] == 0);

        // The form's look-up
        CloudflareDns.work = (a, s) -> overTheSocket(a);
        JSONObject p = parent("old.example.org");
        check("the form's look-up: the zone's account, the parent's records, the name's own (" + p + ")", p.getBoolean("managed")
                && p.getInt("accountId") == 1 && p.getString("accountLabel").equals("Main") && p.getString("zoneName").equals("example.org")
                && p.getString("parentName").equals("example.org") && p.getJSONArray("parentRecords").length() == 2
                && p.getBoolean("alreadyExists") && p.getString("existingContent").equals("CNAME example.org"));
        Map<String, UnaryOperator<JSONObject>> plies = new LinkedHashMap<>();
        plies.put("a zone that does not hold the name", a -> a.put("zoneName", "example.com"));
        plies.put("another parent", a -> a.put("parentName", "other.org"));
        plies.put("an account as text", a -> a.put("account", "1"));
        plies.put("managed as text", a -> a.put("managed", "true"));
        plies.put("a parent's record not an address", a -> { a.getJSONArray("parent").getJSONObject(0).put("content", "203.0.113.5; rm -rf /"); return a; });
        plies.put("a record's proxied as text", a -> { a.getJSONArray("existing").getJSONObject(0).put("proxied", "no"); return a; });
        plies.put("the records missing", a -> { a.remove("existing"); return a; });
        for (Map.Entry<String, UnaryOperator<JSONObject>> l : plies.entrySet()) {
            lie(l.getValue());
            JSONObject got = parent("old.example.org");
            check("  " + l.getKey() + ": not managed, nothing of it shown (" + got + ")", got.toString().equals("{\"managed\":false}"));
        }
        lie(a -> a.put("label", "Main‮<b>"));
        check("  the account's label made printable", parent("old.example.org").getString("accountLabel").equals("Main?<b>"));
        lie(a -> new JSONObject().put("managed", false).put("unknown", new JSONObject().put("key", "server.vhost.dns.accountError")
                .put("values", new JSONObject().put("account", "Main").put("error", "Invalid API Token"))));
        JSONObject unknownForm = parent("old.example.org");
        check("  an account not asked: not managed, and why in the panel's words (" + unknownForm + ")", !unknownForm.getBoolean("managed")
                && unknownForm.optString("unknown").contains("Main") && unknownForm.optString("unknown").contains("Invalid API Token"));
        lie(a -> new JSONObject().put("managed", false).put("unknown", new JSONObject().put("key", "server.common.internalError")));
        check("  a reason not among the expected ones: not managed, nothing of it shown", parent("old.example.org").toString().equals("{\"managed\":false}"));
        lie(a -> { a.put("parentNotRead", true); a.put("parent", new JSONArray()); return a; });
        JSONObject parentUnreadForm = parent("old.example.org");
        check("  the parent's records not read: said to the form (parentNotRead)", parentUnreadForm.getBoolean("managed") && parentUnreadForm.optBoolean("parentNotRead")
                && !parentUnreadForm.has("parentRecords"));
        CloudflareDns.work = (a, s) -> { throw new IOException("closed"); };
        JSONObject noAnswer = parent("old.example.org");
        check("  no answer: not managed, and said (" + noAnswer + "), never just not managed", !noAnswer.getBoolean("managed")
                && noAnswer.optString("unknown").equals(org.daemoxcp.web.i18n.I18n.tr("server.work.noAnswer")));
    }

    // ===================== 4. the TXT questions in Java =====================

    /** A name server of the test's own, on the loopback over UDP: name -> TXT records (each its strings). */
    static final class TinyDns implements AutoCloseable {
        final DatagramSocket socket;
        final Map<String, List<List<String>>> txt = new ConcurrentHashMap<>();
        final Set<String> nx = ConcurrentHashMap.newKeySet();
        final AtomicInteger questions = new AtomicInteger();
        volatile boolean silent;

        TinyDns() throws IOException {
            this(InetAddress.getByName("127.0.0.1"));
        }

        TinyDns(InetAddress at) throws IOException {
            socket = new DatagramSocket(new InetSocketAddress(at, 0));
            Thread t = new Thread(this::serve, "tiny-dns");
            t.setDaemon(true);
            t.start();
        }

        int port() { return socket.getLocalPort(); }

        void serve() {
            byte[] buf = new byte[512];
            while (!socket.isClosed()) {
                try {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    socket.receive(p);
                    questions.incrementAndGet();
                    if (silent) continue;
                    byte[] reply = answer(java.util.Arrays.copyOf(p.getData(), p.getLength()));
                    if (reply != null) socket.send(new DatagramPacket(reply, reply.length, p.getSocketAddress()));
                } catch (IOException e) {
                    if (socket.isClosed()) return;
                }
            }
        }

        static void u16(ByteArrayOutputStream o, int v) { o.write(v >> 8 & 0xff); o.write(v & 0xff); }

        byte[] answer(byte[] q) {
            if (q.length < 12) return null;
            int pos = 12;
            StringBuilder name = new StringBuilder();
            while (pos < q.length && q[pos] != 0) {
                int len = q[pos] & 0xff;
                if (pos + 1 + len > q.length) return null;
                if (name.length() > 0) name.append('.');
                name.append(new String(q, pos + 1, len, StandardCharsets.US_ASCII));
                pos += 1 + len;
            }
            int end = pos + 5;   // the root label, the type, the class
            if (end > q.length) return null;
            String n = name.toString().toLowerCase(Locale.ROOT);
            boolean none = nx.contains(n);
            List<List<String>> records = none ? List.of() : txt.getOrDefault(n, List.of());
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            o.write(q[0]);
            o.write(q[1]);
            o.write(0x84 | (q[2] & 0x01));   // an answer, authoritative, recursion asked as it was
            o.write(none ? 3 : 0);            // NXDOMAIN, or none
            u16(o, 1);
            u16(o, records.size());
            u16(o, 0);
            u16(o, 0);
            o.write(q, 12, end - 12);
            for (List<String> r : records) {
                ByteArrayOutputStream data = new ByteArrayOutputStream();
                for (String s : r) {
                    byte[] b = s.getBytes(StandardCharsets.US_ASCII);
                    data.write(b.length);
                    data.write(b, 0, b.length);
                }
                u16(o, 0xC00C);
                u16(o, 16);
                u16(o, 1);
                u16(o, 0);
                u16(o, 60);
                u16(o, data.size());
                o.write(data.toByteArray(), 0, data.size());
            }
            return o.toByteArray();
        }

        @Override public void close() { socket.close(); }
    }

    static void jndi() throws Exception {
        System.out.println("\n== 4. The TXT questions in Java (JNDI), against a name server of the test's own ==");
        try (TinyDns ns = new TinyDns()) {
            String name = AcmeOrder.PREFIX + "example.org", v = value("jndi");
            ns.txt.put(name, List.of(List.of(v)));
            ns.txt.put("spaced.example.org", List.of(List.of("a b")));
            ns.txt.put("joined.example.org", List.of(List.of("first", "second")));
            ns.txt.put("two.example.org", List.of(List.of("one"), List.of(v)));
            ns.txt.put("empty.example.org", List.of());
            ns.nx.add("nx.example.org");
            int port = ns.port();
            check("a challenge's value, as it is (" + CloudflareDns.jndiTxt("127.0.0.1", port, name) + ")", List.of(v).equals(CloudflareDns.jndiTxt("127.0.0.1", port, name)));
            check("  a value with a space: without JNDI's quotes", List.of("a b").equals(CloudflareDns.jndiTxt("127.0.0.1", port, "spaced.example.org")));
            check("  two strings of one record: one value, never either of them alone (" + CloudflareDns.jndiTxt("127.0.0.1", port, "joined.example.org") + ")",
                    List.of("first second").equals(CloudflareDns.jndiTxt("127.0.0.1", port, "joined.example.org")));
            List<String> two = CloudflareDns.jndiTxt("127.0.0.1", port, "two.example.org");
            check("  two records: both values (" + two + ")", two != null && two.size() == 2 && two.contains("one") && two.contains(v));
            check("  a name without TXT records, and NXDOMAIN: none, said as an empty list (not as no answer)",
                    List.of().equals(CloudflareDns.jndiTxt("127.0.0.1", port, "empty.example.org")) && List.of().equals(CloudflareDns.jndiTxt("127.0.0.1", port, "nx.example.org")));
            int before = ns.questions.get();
            CloudflareDns.jndiTxt("127.0.0.1", port, name);
            CloudflareDns.jndiTxt("127.0.0.1", port, name);
            check("  nothing cached: each question reaches the server", ns.questions.get() - before == 2);
            ns.silent = true;
            long t0 = System.nanoTime();
            List<String> silence = CloudflareDns.jndiTxt("127.0.0.1", port, name);
            long ms = Duration.ofNanos(System.nanoTime() - t0).toMillis();
            ns.silent = false;
            check("  a server that does not answer: null, after JNDI's own tries (" + ms + " ms)", silence == null && ms >= 1500 && ms < 20000);
            int closed;
            try (DatagramSocket s = new DatagramSocket(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))) {
                closed = s.getLocalPort();
            }
            check("  nothing listening: null", CloudflareDns.jndiTxt("127.0.0.1", closed, name) == null);
            check("  a name server's name not resolved: null", CloudflareDns.jndiTxt("no-such-host.invalid", port, name) == null);

            // The whole question the work part asks, from its "visible", through JNDI: the zone's name server by its
            // name. localhost.my.domain is in FreeBSD's own /etc/hosts with ::1 and 127.0.0.1: a server of the test's
            // own listens only on the address Java gives second, so the first one does not answer and the next is asked.
            InetAddress[] local = InetAddress.getAllByName("localhost.my.domain");
            check("the bench: localhost.my.domain is two addresses, ::1 and 127.0.0.1, as in FreeBSD's /etc/hosts (" + java.util.Arrays.toString(local) + ")",
                    local.length == 2 && local[0].isLoopbackAddress() && local[1].isLoopbackAddress() && !local[0].equals(local[1]));
            fresh();
            CloudflareDns.txt = CloudflareDns::jndiTxt;
            int keepPort = CloudflareDns.port;
            try (TinyDns second = new TinyDns(local[local.length - 1])) {
                second.txt.put(name, List.of(List.of(v)));
                CloudflareDns.port = second.port();
                cf.nameServers.put(Z1, List.of("localhost.my.domain"));
                JSONObject rec = new JSONObject().put("account", 1).put("zone", Z1).put("zoneName", "example.org").put("name", name).put("value", v);
                JSONObject seen = overTheSocket(new JSONObject().put("op", "visible").put("records", new JSONArray().put(rec)).put("seconds", 3).put("every", 1));
                check("visible through JNDI: the name server \"localhost.my.domain\" (its first address silent, the next asked) answers with the value ("
                        + seen + ")", seen.isEmpty() && second.questions.get() >= 1);
                second.txt.put(name, List.of(List.of(value("another"))));
                seen = overTheSocket(new JSONObject().put("op", "visible").put("records", new JSONArray().put(rec)).put("seconds", 2).put("every", 1));
                check("  another value only: not seen, said (" + seen + ")", saidKey(seen, "refused").equals("server.acme.why.nsNoAnswer"));
                int asked = second.questions.get();
                cf.nameServers.put(Z1, List.of("localhost"));
                seen = overTheSocket(new JSONObject().put("op", "visible").put("records", new JSONArray().put(rec)).put("seconds", 2).put("every", 1));
                check("  a name server's name without a dot (\"localhost\"): refused before any question, said", saidKey(seen, "refused").equals("server.acme.why.nsUnknown")
                        && second.questions.get() == asked);
            } finally {
                CloudflareDns.port = keepPort;
            }
        }
    }

    // ===================== 5. in the sources =====================

    static void sources() throws Exception {
        System.out.println("\n== 5. In the sources ==");
        Path src = Path.of("src/main/java/org/daemoxcp/web");
        boolean clean = true;
        StringBuilder found = new StringBuilder();
        for (String f : new String[] { "system/AcmeDns.java", "system/VirtualHost.java", "system/SiteAcme.java", "system/SiteMaking.java",
                "system/SiteOps.java", "system/SiteUpdate.java", "system/SiteCertificate.java" }) {
            String t = Files.readString(src.resolve(f));
            for (String no : new String[] { "apiToken", "listCloudflareAccounts", "getCloudflareAccount", "SSLWebServer.CF.", "new CloudflareManager", "drill", "CloudflareDns.cf", "CloudflareDns.accounts" })
                if (t.contains(no)) { clean = false; found.append(f).append(": ").append(no).append("; "); }
        }
        check("root's classes hold no token, read no account, make no Cloudflare client, run no drill (" + found + ")", clean);
        String cfd = Files.readString(src.resolve("system/CloudflareDns.java"));
        check("the TXT questions in Java: no command run", !cfd.contains("ProcessBuilder") && !cfd.contains("Runtime.getRuntime"));
        String main = Files.readString(src.resolve("WorkPartMain.java"));
        check("the call registered in the work part, and only there", main.contains("org.daemoxcp.web.system.CloudflareDns.CALL, org.daemoxcp.web.system.CloudflareDns::serve")
                && !Files.readString(src.resolve("RootPartStart.java")).contains("CloudflareDns::serve"));
    }

    // ===================== 6. an internal answer, bounded =====================

    static void bounded() throws Exception {
        System.out.println("\n== 6. An internal answer read up to its bound, never whole ==");
        Class<?> rc = Class.forName("org.daemoxcp.web.webserver.RootChannel");
        java.lang.reflect.Field f = rc.getDeclaredField("MAX_BODY");
        f.setAccessible(true);
        long max = f.getLong(null);
        long[] given = new long[1];
        // Three times the bound and then the end: a read without a bound fails the check below, not the run's memory.
        InputStream endless = new InputStream() {
            @Override public int read() {
                if (given[0] >= 3 * max) return -1;
                given[0]++;
                return 'x';
            }
            @Override public int read(byte[] b, int off, int len) {
                if (given[0] >= 3 * max) return -1;
                int n = (int) Math.min(len, 3 * max - given[0]);
                java.util.Arrays.fill(b, off, off + n, (byte) 'x');
                given[0] += n;
                return n;
            }
        };
        boolean refused = false;
        try {
            call(rc, "answer", new Class<?>[] { InputStream.class, String.class }, endless, "cloudflare_dns");
        } catch (IOException e) {
            refused = e.getMessage().contains("longer than");
        }
        check("an endless answer: refused after " + (max + 1) + " bytes read (" + given[0] + ")", refused && given[0] == max + 1);
        byte[] ok = (byte[]) call(rc, "answer", new Class<?>[] { InputStream.class, String.class },
                new java.io.ByteArrayInputStream("{\"ok\":true}".getBytes(StandardCharsets.UTF_8)), "cloudflare_dns");
        check("  a short one: read whole", new String(ok, StandardCharsets.UTF_8).equals("{\"ok\":true}"));
    }
}
