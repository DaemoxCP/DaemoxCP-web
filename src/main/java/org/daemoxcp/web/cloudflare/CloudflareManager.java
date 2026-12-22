package org.daemoxcp.web.cloudflare;

import org.json.JSONArray;
import org.daemoxcp.web.i18n.I18n;
import org.json.JSONObject;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Minimal client for the Cloudflare API used by the Web Panel.
 *
 * Functions:
 *  - token verification (GET /user/tokens/verify)
 *  - lookup of the apex zone for a domain (walks up the subdomains)
 *  - list of the zones of an account
 *  - reading the DNS record of a name (to clone the parent domain's one)
 *  - list of the records of a name, and deletion of a record (when deleting a virtual host)
 *  - creation of a DNS record (A/CNAME/...) for a subdomain
 *
 * Stateless: the token is passed on every call. The persistence of the
 * accounts (token + label) is handled by DatabaseManager.
 */
public class CloudflareManager {
    private static final java.util.logging.Logger LOGGER = java.util.logging.Logger.getLogger(CloudflareManager.class.getName());


    private static final String API_BASE = "https://api.cloudflare.com/client/v4";
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15)).build();
    /** Cloudflare's API; another only for a test's own client, which answers as Cloudflare does. */
    private final String base;

    public CloudflareManager() {
        this(API_BASE);
    }

    /** A client of another address that answers as Cloudflare's API does: the tests' (SiteAcmeTest). */
    public CloudflareManager(String base) {
        this.base = base;
    }

    // ===================== API calls =====================

    private HttpResponse<String> call(String method, String path, String token, String jsonBody) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder()
                .uri(URI.create(base + path))
                .timeout(Duration.ofSeconds(20))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json");

        HttpRequest.BodyPublisher pub = (jsonBody == null)
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8);

        if ("GET".equalsIgnoreCase(method))         b.GET();
        else if ("DELETE".equalsIgnoreCase(method)) b.DELETE();
        else                                         b.method(method.toUpperCase(), pub);

        return http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    /** Checks that the token is valid and active. */
    public TokenCheck verifyToken(String token) {
        try {
            if (token == null || token.isBlank()) return new TokenCheck(false, Reason.of("server.cfw.noToken"), null);
            HttpResponse<String> resp = call("GET", "/user/tokens/verify", token, null);
            JSONObject body = new JSONObject(resp.body());
            if (!body.optBoolean("success", false)) {
                return new TokenCheck(false, extractError(body), null);
            }
            JSONObject result = body.optJSONObject("result");
            String status = result == null ? "" : result.optString("status", "");
            if (!"active".equalsIgnoreCase(status)) {
                return new TokenCheck(false, Reason.of("server.cfw.tokenStatus", java.util.Map.of("status", status)), status);
            }
            return new TokenCheck(true, Reason.of("server.cfw.tokenOk"), status);
        } catch (Exception e) {
            return new TokenCheck(false, failure("the token check", e), null);
        }
    }

    /**
     * Finds the Cloudflare zone for a domain, walking up from the subdomains
     * to the apex zone (e.g. blog.example.com -> example.com).
     */
    public ZoneLookup findZone(String token, String domain) {
        try {
            if (token == null || token.isBlank()) return new ZoneLookup(false, null, null, Reason.of("server.cfw.noToken"));
            String candidate = domain == null ? "" : domain.trim().toLowerCase();
            while (candidate != null && candidate.contains(".")) {
                String path = "/zones?name=" + URLEncoder.encode(candidate, StandardCharsets.UTF_8) + "&status=active";
                HttpResponse<String> resp = call("GET", path, token, null);
                JSONObject body = new JSONObject(resp.body());
                if (body.optBoolean("success", false)) {
                    JSONArray arr = body.optJSONArray("result");
                    // An answer without its list is not "no zone": the look-up failed (until 18/12/2026 it went on).
                    if (arr == null) return new ZoneLookup(false, null, null, Reason.of("server.cfw.notAList"), true);
                    if (arr.length() > 0) {
                        JSONObject z = arr.getJSONObject(0);
                        return new ZoneLookup(true, z.getString("id"), z.getString("name"), null);
                    }
                } else {
                    return new ZoneLookup(false, null, null, extractError(body), true);
                }
                int dot = candidate.indexOf('.');
                if (dot < 0) break;
                candidate = candidate.substring(dot + 1);
            }
            return new ZoneLookup(false, null, null, Reason.of("server.cfw.noZone", java.util.Map.of("d", String.valueOf(domain))));
        } catch (Exception e) {
            return new ZoneLookup(false, null, null, failure("a zone look-up", e), true);
        }
    }

    /**
     * The record of the name that stops a new one of this type, or null: a record of the same type, or a CNAME (a
     * name with a CNAME has nothing else), or anything when the new one is a CNAME. An A and an AAAA live together:
     * before, any record blocked any other, and a name with an A could never get its AAAA. Pure.
     */
    public static DnsRecord blocking(List<DnsRecord> existing, String type) {
        for (DnsRecord r : existing) {
            if ("CNAME".equals(type) || "CNAME".equals(r.type) || r.type.equals(type)) return r;
        }
        return null;
    }

    /**
     * Creates a DNS record. It never overwrites what is there: a record that blocks it ({@link #blocking}) gives an
     * explicit error result (so as not to break existing configs).
     */
    public RecordOp createRecord(String token, String zoneId, String type, String name,
                                 String content, boolean proxied, int ttl) {
        try {
            RecordList there = listRecords(token, zoneId, name);
            if (!there.ok) return new RecordOp(false, null, there.reason);
            DnsRecord existing = blocking(there.records, type);
            if (existing != null) {
                return new RecordOp(false, null,
                        Reason.of("server.cfw.exists", java.util.Map.of("type", String.valueOf(existing.type), "name", String.valueOf(name), "content", String.valueOf(existing.content))));
            }
            JSONObject payload = new JSONObject();
            payload.put("type", type);
            payload.put("name", name);
            payload.put("content", content);
            payload.put("ttl", ttl <= 0 ? 1 : ttl); // 1 = automatic
            // proxied is valid only for A/AAAA/CNAME
            if (type.equals("A") || type.equals("AAAA") || type.equals("CNAME")) {
                payload.put("proxied", proxied);
            }
            HttpResponse<String> resp = call("POST", "/zones/" + zoneId + "/dns_records", token, payload.toString());
            JSONObject body = new JSONObject(resp.body());
            if (body.optBoolean("success", false)) {
                JSONObject r = body.optJSONObject("result");
                return new RecordOp(true, r == null ? null : r.optString("id", null), Reason.of("server.cfw.created"));
            }
            return new RecordOp(false, null, extractError(body));
        } catch (Exception e) {
            return new RecordOp(false, null, failure("a record made", e));
        }
    }

    /**
     * How many pages a list of Cloudflare's has, from one page of it; -1 when that page is not a list one can trust:
     * no "result" array, or a full page with no "result_info" to say whether more follow. Until 18/12/2026 a missing
     * result was no record and a missing result_info one page: a part of a list taken for all of it, "not on
     * Cloudflare" or "nobody points to it" said of names that are there.
     */
    static int pages(JSONObject body, int perPage) {
        JSONArray arr = body.optJSONArray("result");
        if (arr == null) return -1;
        JSONObject info = body.optJSONObject("result_info");
        if (info != null && info.opt("total_pages") instanceof Integer n && n >= 0) return Math.max(1, n);
        return arr.length() < perPage ? 1 : -1;
    }

    /**
     * The active zones the token sees, all pages. One call per page, instead of one for every
     * level of every name like findZone: it is needed when there is more than one name to look up.
     */
    public ZoneList listZones(String token) {
        List<Zone> zones = new ArrayList<>();
        try {
            if (token == null || token.isBlank()) return new ZoneList(false, zones, Reason.of("server.cfw.noToken"));
            for (int page = 1; ; page++) {
                HttpResponse<String> resp = call("GET", "/zones?status=active&per_page=50&page=" + page, token, null);
                JSONObject body = new JSONObject(resp.body());
                if (!body.optBoolean("success", false)) return new ZoneList(false, zones, extractError(body));
                int pages = pages(body, 50);
                if (pages < 0) return new ZoneList(false, zones, Reason.of("server.cfw.notAList"));
                JSONArray arr = body.getJSONArray("result");
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject z = arr.getJSONObject(i);
                    zones.add(new Zone(z.getString("id"), z.getString("name").toLowerCase(Locale.ROOT)));
                }
                if (page >= pages) return new ZoneList(true, zones, null);
                // A partial list would report "not on Cloudflare" for names that are there.
                if (page >= 20) return new ZoneList(false, zones, Reason.of("server.cfw.tooManyZones"));
            }
        } catch (Exception e) {
            return new ZoneList(false, zones, failure("the zones listed", e));
        }
    }

    /**
     * All the records with exactly this name, of any type. An API error stays an error: "no record" and
     * "Cloudflare did not answer" are not the same thing.
     */
    public RecordList listRecords(String token, String zoneId, String name) {
        List<DnsRecord> records = new ArrayList<>();
        try {
            if (!isCloudflareId(zoneId)) return new RecordList(false, records, Reason.of("server.cfw.badZone"));
            for (int page = 1; ; page++) {
                String path = "/zones/" + zoneId + "/dns_records?per_page=100&page=" + page
                        + "&name=" + URLEncoder.encode(name, StandardCharsets.UTF_8);
                HttpResponse<String> resp = call("GET", path, token, null);
                JSONObject body = new JSONObject(resp.body());
                if (!body.optBoolean("success", false)) return new RecordList(false, records, extractError(body));
                int pages = pages(body, 100);
                if (pages < 0) return new RecordList(false, records, Reason.of("server.cfw.notAList"));
                JSONArray arr = body.getJSONArray("result");
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject r = arr.getJSONObject(i);
                    // The API filter is already exact; checking it again costs nothing.
                    if (!r.optString("name", "").equalsIgnoreCase(name)) continue;
                    records.add(new DnsRecord(r.getString("id"), r.getString("type"),
                            r.getString("name"), r.optString("content", ""),
                            r.optBoolean("proxied", false), r.optInt("ttl", 1)));
                }
                if (page >= pages) return new RecordList(true, records, null);
                if (page >= 10) return new RecordList(false, records, Reason.of("server.cfw.tooManyRecords", java.util.Map.of("name", String.valueOf(name))));
            }
        } catch (Exception e) {
            return new RecordList(false, records, failure("a name's records listed", e));
        }
    }

    /**
     * All the records of a zone, all pages. It is needed to know who points to a name (an MX, a
     * CNAME, an SRV) before removing it. A partial list is an error, not a list: it would say
     * "nobody points to it" of a name that someone uses.
     */
    public RecordList listAllRecords(String token, String zoneId) {
        List<DnsRecord> records = new ArrayList<>();
        try {
            if (!isCloudflareId(zoneId)) return new RecordList(false, records, Reason.of("server.cfw.badZone"));
            for (int page = 1; ; page++) {
                HttpResponse<String> resp = call("GET", "/zones/" + zoneId + "/dns_records?per_page=100&page=" + page, token, null);
                JSONObject body = new JSONObject(resp.body());
                if (!body.optBoolean("success", false)) return new RecordList(false, records, extractError(body));
                int pages = pages(body, 100);
                if (pages < 0) return new RecordList(false, records, Reason.of("server.cfw.notAList"));
                JSONArray arr = body.getJSONArray("result");
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject r = arr.getJSONObject(i);
                    records.add(new DnsRecord(r.getString("id"), r.getString("type"),
                            r.getString("name"), r.optString("content", ""),
                            r.optBoolean("proxied", false), r.optInt("ttl", 1)));
                }
                if (page >= pages) return new RecordList(true, records, null);
                if (page >= 50) return new RecordList(false, records, Reason.of("server.cfw.tooManyZoneRecords"));
            }
        } catch (Exception e) {
            return new RecordList(false, records, failure("a zone's records listed", e));
        }
    }

    /** Deletes a record by its identifier. */
    public RecordOp deleteRecord(String token, String zoneId, String recordId) {
        try {
            if (!isCloudflareId(zoneId) || !isCloudflareId(recordId))
                return new RecordOp(false, recordId, Reason.of("server.cfw.badId"));
            HttpResponse<String> resp = call("DELETE", "/zones/" + zoneId + "/dns_records/" + recordId, token, null);
            JSONObject body = new JSONObject(resp.body());
            if (body.optBoolean("success", false)) return new RecordOp(true, recordId, Reason.of("server.cfw.deleted"));
            return new RecordOp(false, recordId, extractError(body));
        } catch (Exception e) {
            return new RecordOp(false, recordId, failure("a record removed", e));
        }
    }

    /**
     * The name servers Cloudflare gave the zone (its {@code name_servers}), each a host name or an address as Cloudflare
     * wrote it; an error when Cloudflare does not say them (VHOST-OVERHAUL.md stage 4: a TXT record is asked of them
     * before Let's Encrypt is told it is there).
     */
    public NameServers zoneNameServers(String token, String zoneId) {
        List<String> out = new ArrayList<>();
        try {
            if (!isCloudflareId(zoneId)) return new NameServers(false, out, Reason.of("server.cfw.badZone"));
            HttpResponse<String> resp = call("GET", "/zones/" + zoneId, token, null);
            JSONObject body = new JSONObject(resp.body());
            if (!body.optBoolean("success", false)) return new NameServers(false, out, extractError(body));
            JSONObject zone = body.optJSONObject("result");
            JSONArray ns = zone == null ? null : zone.optJSONArray("name_servers");
            if (ns != null) for (int i = 0; i < ns.length() && out.size() < 8; i++) {
                String n = ns.optString(i, "").trim().toLowerCase(Locale.ROOT);
                if (n.endsWith(".")) n = n.substring(0, n.length() - 1);
                if (n.matches("[a-z0-9.:-]{1,253}")) out.add(n);
            }
            if (out.isEmpty()) return new NameServers(false, out, Reason.of("server.cfw.noNameServers"));
            return new NameServers(true, out, null);
        } catch (Exception e) {
            return new NameServers(false, out, failure("a zone's name servers", e));
        }
    }

    /**
     * A TXT record with this value, the identifier of the record that holds it: a new one, or the one already there with
     * this very value (Cloudflare refuses a second identical record). Other TXT records of the name are left as they are:
     * a name may hold several (an ACME challenge for the name and for its wildcard).
     */
    public RecordOp addTxtRecord(String token, String zoneId, String name, String value, int ttl) {
        try {
            RecordList there = listRecords(token, zoneId, name);
            if (!there.ok) return new RecordOp(false, null, there.reason);
            for (DnsRecord r : there.records)
                if ("TXT".equals(r.type) && (value.equals(r.content) || ("\"" + value + "\"").equals(r.content)))
                    return new RecordOp(true, r.id, Reason.of("server.cfw.created"));
            JSONObject payload = new JSONObject().put("type", "TXT").put("name", name).put("content", value).put("ttl", ttl);
            HttpResponse<String> resp = call("POST", "/zones/" + zoneId + "/dns_records", token, payload.toString());
            JSONObject body = new JSONObject(resp.body());
            if (body.optBoolean("success", false)) {
                JSONObject r = body.optJSONObject("result");
                String id = r == null ? null : r.optString("id", null);
                if (!isCloudflareId(id)) return new RecordOp(false, null, Reason.of("server.cfw.badId"));
                return new RecordOp(true, id, Reason.of("server.cfw.created"));
            }
            return new RecordOp(false, null, extractError(body));
        } catch (Exception e) {
            return new RecordOp(false, null, failure("a TXT record made", e));
        }
    }

    /** Cloudflare zones and records have identifiers of 32 hexadecimal digits. */
    public static boolean isCloudflareId(String s) {
        return s != null && s.matches("[0-9a-f]{32}");
    }

    // ===================== Helpers =====================

    /**
     * The reason of a call that never got Cloudflare's answer: the exception's kind only, its text in the log (rule
     * r19: an exception's message may hold a host, an address, a path, and is never put in a sentence for the page).
     */
    static Reason failure(String what, Exception e) {
        LOGGER.log(java.util.logging.Level.WARNING, "Cloudflare not reached (" + what + ")", e);
        return Reason.of("server.cfw.error", java.util.Map.of("kind", e.getClass().getSimpleName()));
    }

    /** Cloudflare's own words for a refusal (its first error's message), or the panel's when it gave none. */
    private Reason extractError(JSONObject body) {
        try {
            JSONArray errors = body.optJSONArray("errors");
            if (errors != null && errors.length() > 0) {
                JSONObject e0 = errors.getJSONObject(0);
                String said = e0.optString("message", "");
                return !said.isEmpty() ? Reason.words(said)
                        : Reason.of("server.cfw.cfCode", java.util.Map.of("c", String.valueOf(e0.optInt("code", 0))));
            }
        } catch (Exception ignore) {}
        return Reason.of("server.cfw.unknown");
    }

    /**
     * Why a call went as it did: words of the panel's (a language key of {@link #KEYS} and its values, translated where
     * they are shown) or Cloudflare's own words, as they came. The work part sends it so to root, which translates it in
     * the language of whoever reads it (SITES-OUT-OF-ROOT.md stage 6b): never as text already translated in the work
     * part's language, and never letters lost on the way (an accent made "?" by what root lets through).
     */
    public record Reason(String key, java.util.Map<String, String> values, String words) {
        public Reason {
            if (key != null && !KEYS.contains(key)) throw new IllegalArgumentException("not a key of CloudflareManager's");
            values = values == null ? java.util.Map.of() : java.util.Map.copyOf(values);
        }

        public static Reason of(String key) {
            return new Reason(key, java.util.Map.of(), null);
        }

        public static Reason of(String key, java.util.Map<String, String> values) {
            return new Reason(key, values, null);
        }

        /** Cloudflare's own words: the same in every language. */
        public static Reason words(String words) {
            return new Reason(null, java.util.Map.of(), words == null ? "" : words);
        }

        /** In the language of the current request. */
        public String text() {
            return key == null ? words : I18n.tr(key, values);
        }
    }

    /** The language keys of the panel's own words in a {@link Reason}: the only ones root takes from the work part for one. */
    public static final java.util.Set<String> KEYS = java.util.Set.of("server.cfw.noToken", "server.cfw.tokenOk",
            "server.cfw.tokenStatus", "server.cfw.noZone", "server.cfw.exists", "server.cfw.created", "server.cfw.badZone",
            "server.cfw.tooManyZones", "server.cfw.tooManyRecords", "server.cfw.tooManyZoneRecords", "server.cfw.badId",
            "server.cfw.deleted", "server.cfw.noNameServers", "server.cfw.error", "server.cfw.cfCode", "server.cfw.unknown",
            "server.cfw.notAList");

    public static String maskToken(String token) {
        if (token == null || token.isBlank()) return "";
        String t = token.trim();
        if (t.length() <= 8) return "****";
        return t.substring(0, 4) + "…" + t.substring(t.length() - 4);
    }

    // ===================== Result types =====================

    /** A reason's text in the language of the current request; null for none (a success that says nothing). */
    private static String text(Reason r) {
        return r == null ? null : r.text();
    }

    public static class TokenCheck {
        public final boolean valid; public final String message; public final Reason reason; public final String status;
        public TokenCheck(boolean valid, Reason reason, String status) {
            this.valid = valid; this.reason = reason; this.message = text(reason); this.status = status;
        }
    }

    /** A zone looked for: found, or not there ({@code failed} false), or not known because Cloudflare refused or did not answer. */
    public static class ZoneLookup {
        public final boolean found; public final String zoneId; public final String zoneName; public final String error;
        public final Reason reason; public final boolean failed;
        public ZoneLookup(boolean found, String zoneId, String zoneName, Reason reason) {
            this(found, zoneId, zoneName, reason, false);
        }
        public ZoneLookup(boolean found, String zoneId, String zoneName, Reason reason, boolean failed) {
            this.found = found; this.zoneId = zoneId; this.zoneName = zoneName; this.reason = reason; this.error = text(reason);
            this.failed = failed;
        }
    }

    public static class DnsRecord {
        public final String id; public final String type; public final String name;
        public final String content; public final boolean proxied; public final int ttl;
        public DnsRecord(String id, String type, String name, String content, boolean proxied, int ttl) {
            this.id = id; this.type = type; this.name = name; this.content = content; this.proxied = proxied; this.ttl = ttl;
        }
    }

    public static class RecordOp {
        public final boolean success; public final String recordId; public final String message; public final Reason reason;
        public RecordOp(boolean success, String recordId, Reason reason) {
            this.success = success; this.recordId = recordId; this.reason = reason; this.message = text(reason);
        }
    }

    public static class NameServers {
        public final boolean ok; public final List<String> names; public final String error; public final Reason reason;
        public NameServers(boolean ok, List<String> names, Reason reason) {
            this.ok = ok; this.names = names; this.reason = reason; this.error = text(reason);
        }
    }

    public static class Zone {
        public final String id; public final String name;
        public Zone(String id, String name) { this.id = id; this.name = name; }
    }

    public static class ZoneList {
        public final boolean ok; public final List<Zone> zones; public final String error; public final Reason reason;
        public ZoneList(boolean ok, List<Zone> zones, Reason reason) {
            this.ok = ok; this.zones = zones; this.reason = reason; this.error = text(reason);
        }
    }

    public static class RecordList {
        public final boolean ok; public final List<DnsRecord> records; public final String error; public final Reason reason;
        public RecordList(boolean ok, List<DnsRecord> records, Reason reason) {
            this.ok = ok; this.records = records; this.reason = reason; this.error = text(reason);
        }
    }
}
