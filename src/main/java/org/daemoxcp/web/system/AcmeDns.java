package org.daemoxcp.web.system;

import org.daemoxcp.web.cloudflare.CloudflareManager;
import org.daemoxcp.web.i18n.Translated;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;

/**
 * The TXT records of an ACME order, written at Cloudflare by the panel itself (VHOST-OVERHAUL.md stage 4): acme.sh never
 * gets a token. Root keeps the order's logic and asks the work part for each step (CloudflareDns, SITES-OUT-OF-ROOT.md
 * stage 6b): each name's zone among the panel's Cloudflare accounts, each record written, the zone's own name servers
 * asked until each of them answers with the value ({@link #visible}), the way Let's Encrypt asks them, and at the end,
 * whatever happened, the records removed ({@link #remove}). Root holds no Cloudflare token, runs no DNS question, and
 * checks every answer: a key it does not expect, an identifier that is not one, a zone that does not hold the name are
 * a wrong answer, said as such.
 *
 * <p>Each record is remembered in the panel's settings before the work part is asked to write it, and again with its
 * identifier once it is written: a panel stopped halfway, a work part that did not answer, a Cloudflare that made the
 * record and timed out, all leave it remembered, and {@link #removeLeftovers} removes it at the next start (a record
 * whose identifier never came back is looked for by its name and its value, the order's own random one).
 */
public final class AcmeDns {

    private static final Logger LOGGER = Logger.getLogger(AcmeDns.class.getName());

    private AcmeDns() {}

    /** How long the name servers are waited for, and how often asked (by the work part). */
    static Duration waitFor = Duration.ofMinutes(3), every = Duration.ofSeconds(5);
    /** The TTL of the records: Cloudflare's least. */
    static final int TTL = 60;
    /** The panel's setting with the records written and not yet removed. */
    static final String PENDING = "acme_txt_pending";
    /**
     * How long root waits for one step's answer: the work part asks Cloudflare at most a few times per step, each
     * request ending within 35 seconds (CloudflareManager: 15 to connect, 20 to answer).
     */
    static final long STEP_SECONDS = 120;

    /** What the work part may say about an order: anything else is a wrong answer. */
    static final Set<String> SAID = Set.of("server.acme.noAccount", "server.acme.cfFailed", "server.acme.noZone",
            "server.acme.why.cfNotWritten", "server.acme.why.nsUnknown", "server.acme.why.interrupted", "server.acme.why.nsNoAnswer");

    /** A record the panel wrote; its identifier empty while Cloudflare's has not come back. */
    public record Placed(int account, String zoneId, String recordId, String name, String value) {
        JSONObject json() {
            return new JSONObject().put("account", account).put("zone", zoneId).put("record", recordId).put("name", name).put("value", value);
        }
    }

    /** Where a name's zone is: the account that holds it (its number and label) and the zone. */
    public record Zone(int account, String accountLabel, String zoneId, String zoneName) {}

    /** The log of the job. */
    public interface Log { void line(String s); }

    /** An order stopped before Let's Encrypt is asked anything more, and why, in each language. */
    public static final class Refused extends IllegalStateException {
        public final transient Translated why;

        Refused(Translated why) {
            super(why.english());
            this.why = why;
        }
    }

    /** The work part's answer to a step, or Refused when it does not answer. */
    private static JSONObject ask(JSONObject question) {
        try {
            return CloudflareDns.ask(question, STEP_SECONDS);
        } catch (IOException e) {
            LOGGER.warning("[AcmeDns] the work part did not answer (" + question.optString("op") + "): " + e.getMessage());
            throw new Refused(Translated.of("server.work.noAnswer"));
        }
    }

    /** A wrong answer of the work part: logged, said as such, nothing of it shown. */
    private static Refused wrong(String what) {
        LOGGER.warning("[AcmeDns] the work part's answer is not one (" + what + ")");
        return new Refused(Translated.of("server.work.badAnswer"));
    }

    /**
     * The zone of each name among the panel's accounts (the work part looks, the most specific zone when two accounts
     * hold one of it): name to zone, or {@link Refused} that says which name none of them holds, or that Cloudflare
     * refused or did not answer for an account when no other holds it. Each zone checked: its account a number, its
     * identifier Cloudflare's shape, its name a host name that holds the name asked.
     */
    public static Map<String, Zone> zones(List<String> names) {
        JSONObject answer = ask(new JSONObject().put("op", "zones").put("names", new JSONArray(names)));
        if (answer.has("refused")) throw refused(answer.opt("refused"), "zones");
        JSONObject given = answer.optJSONObject("zones");
        if (given == null || given.length() != names.size()) throw wrong("zones");
        Map<String, Zone> out = new LinkedHashMap<>();
        for (String name : names) {
            JSONObject z = given.optJSONObject(name);
            if (z == null) throw wrong("zones");
            String zoneId = z.optString("zone"), zoneName = CloudflareDns.hostName(z.optString("zoneName"));
            if (!(z.opt("account") instanceof Integer account) || account < 1 || !CloudflareManager.isCloudflareId(zoneId)
                    || zoneName == null || !(name.equals(zoneName) || name.endsWith("." + zoneName)))
                throw wrong("zones");
            out.put(name, new Zone(account, CloudflareDns.plain(z.optString("label")), zoneId, zoneName));
        }
        return out;
    }

    /** What the work part said as a refusal: its words when they are expected, a wrong answer otherwise. */
    private static Refused refused(Object said, String what) {
        Translated why = CloudflareDns.said(said, SAID);
        return why != null ? new Refused(why) : wrong(what);
    }

    /**
     * The records written, each remembered before the work part is asked and again with its identifier. {@link Refused}
     * when one is not written: the ones already written, and that one (Cloudflare may have made it all the same), are
     * removed first.
     */
    public static List<Placed> place(List<AcmeOrder.Txt> records, Map<String, Zone> zones, Log log) {
        List<Placed> placed = new ArrayList<>();
        for (AcmeOrder.Txt t : records) {
            String name = t.name().substring(AcmeOrder.PREFIX.length());
            Zone z = zones.get(name);
            if (z == null) {
                remove(placed, log);
                throw new Refused(Translated.of("server.acme.why.noZoneFor", Map.of("name", name)));
            }
            Placed asked = new Placed(z.account(), z.zoneId(), "", t.name(), t.value());
            remember(asked);
            JSONObject answer;
            try {
                answer = ask(new JSONObject().put("op", "add").put("account", z.account()).put("zone", z.zoneId())
                        .put("name", t.name()).put("value", t.value()));
            } catch (Refused e) {
                placed.add(asked);
                remove(placed, log);
                throw e;
            }
            String id = answer.optString("record");
            if (answer.has("refused") || !CloudflareManager.isCloudflareId(id)) {
                placed.add(asked);
                remove(placed, log);
                throw answer.has("refused") ? refused(answer.opt("refused"), "add") : wrong("add");
            }
            Placed p = new Placed(z.account(), z.zoneId(), id, t.name(), t.value());
            replace(asked, p);
            placed.add(p);
            log.line("TXT " + t.name() + " written at Cloudflare (zone " + z.zoneName() + ")");
        }
        return placed;
    }

    /**
     * Null when every name server of each record's zone answers with its value, otherwise which record is not seen
     * after {@link #waitFor}. The work part asks each name server directly, in Java, as Let's Encrypt will.
     */
    public static Translated visible(List<Placed> placed, Map<String, Zone> zones, Log log) {
        JSONArray records = new JSONArray();
        for (Placed p : placed) {
            Zone z = null;
            for (Zone x : zones.values()) if (x.zoneId().equals(p.zoneId())) z = x;
            if (z == null) throw new IllegalStateException("no zone " + p.zoneId());
            records.put(new JSONObject().put("account", p.account()).put("zone", p.zoneId()).put("zoneName", z.zoneName())
                    .put("name", p.name()).put("value", p.value()));
        }
        long seconds = Math.max(1, waitFor.toSeconds());
        JSONObject answer;
        try {
            answer = CloudflareDns.ask(new JSONObject().put("op", "visible").put("records", records).put("seconds", seconds)
                    .put("every", Math.max(1, Math.min(60, every.toSeconds()))), seconds + STEP_SECONDS);
        } catch (IOException e) {
            LOGGER.warning("[AcmeDns] the work part did not answer (visible): " + e.getMessage());
            return Translated.of("server.work.noAnswer");
        }
        if (answer.isEmpty()) {
            log.line("every name server answers with the TXT records");
            return null;
        }
        Translated why = answer.length() == 1 ? CloudflareDns.said(answer.opt("refused"), SAID) : null;
        if (why != null) return why;
        LOGGER.warning("[AcmeDns] the work part's answer is not one (visible)");
        return Translated.of("server.work.badAnswer");
    }

    /**
     * The records removed at Cloudflare, and forgotten when gone; one that stays is said and kept for the next start.
     * The work part removes one only when Cloudflare shows, under the remembered id, the order's own TXT record (its name
     * and its value): the id alone, read back from the panel's settings, never decides what goes; a record whose id never
     * came back is looked for by its name and its value.
     */
    public static void remove(List<Placed> placed, Log log) {
        for (Placed p : placed) {
            JSONObject answer;
            try {
                answer = CloudflareDns.ask(new JSONObject().put("op", "remove").put("account", p.account()).put("zone", p.zoneId())
                        .put("record", p.recordId()).put("name", p.name()).put("value", p.value()), STEP_SECONDS);
            } catch (IOException e) {
                LOGGER.warning("[AcmeDns] the work part did not answer (remove): " + e.getMessage());
                log.line("TXT " + p.name() + " NOT removed (the panel's work part did not answer): the next start tries again");
                continue;
            }
            switch (answer.optString("found")) {
                case "no_account" -> {
                    log.line("TXT " + p.name() + " NOT removed: its Cloudflare account is no longer the panel's");
                    forget(p);
                }
                case "unknown" -> log.line("TXT " + p.name() + " NOT removed (Cloudflare did not list the name's records): the next start tries again");
                case "gone" -> {
                    forget(p);
                    log.line("TXT " + p.name() + " no longer at Cloudflare");
                }
                case "other" -> {
                    forget(p);
                    log.line("TXT " + p.name() + ": the record " + p.recordId() + " at Cloudflare is not the order's (another type or value): left alone");
                }
                case "ours" -> {
                    if (Boolean.TRUE.equals(answer.opt("removed"))) {
                        forget(p);
                        log.line("TXT " + p.name() + " removed at Cloudflare");
                    } else {
                        Translated why = CloudflareDns.reason(answer.opt("why"));
                        log.line("TXT " + p.name() + " NOT removed (" + (why == null ? "the work part did not say why" : why.english())
                                + "): the next start tries again");
                    }
                }
                default -> {
                    LOGGER.warning("[AcmeDns] the work part's answer is not one (remove)");
                    log.line("TXT " + p.name() + " NOT removed (the panel's work part gave an answer that is not one): the next start tries again");
                }
            }
        }
    }

    /** The records an order left behind (the panel stopped halfway), removed: at the start, and before each order. */
    public static void removeLeftovers(Log log) {
        List<Placed> left = pending();
        if (left.isEmpty()) return;
        log.line(left.size() + " TXT record(s) left by an order that did not end: removed");
        remove(left, log);
    }

    // ===================== remembered =====================

    /** The records written and not yet removed, each checked as the panel writes it (anything else is left out). */
    static synchronized List<Placed> pending() {
        List<Placed> out = new ArrayList<>();
        String v = SitePhp.settings.get(PENDING);
        if (v == null || v.isBlank()) return out;
        try {
            JSONArray a = new JSONArray(v);
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.optJSONObject(i);
                if (o == null) continue;
                String zone = o.optString("zone", ""), record = o.optString("record", ""), name = o.optString("name", "");
                if (!CloudflareManager.isCloudflareId(zone) || !(record.isEmpty() || CloudflareManager.isCloudflareId(record))
                        || !name.startsWith(AcmeOrder.PREFIX) || !org.daemoxcp.web.security.PemTls.dnsName(name.substring(AcmeOrder.PREFIX.length()))
                        || !AcmeOrder.challengeValue(o.optString("value", "")))
                    continue;
                out.add(new Placed(o.optInt("account", 0), zone, record, name, o.optString("value", "")));
            }
        } catch (Exception e) {
            LOGGER.warning("[AcmeDns] " + PENDING + " is not a list: forgotten");
        }
        return out;
    }

    private static synchronized void remember(Placed p) {
        List<Placed> all = pending();
        if (!all.contains(p)) all.add(p);
        save(all);
    }

    private static synchronized void forget(Placed p) {
        List<Placed> all = pending();
        all.removeIf(x -> same(x, p));
        save(all);
    }

    /** The asked record, written: remembered with its identifier in its place. */
    private static synchronized void replace(Placed asked, Placed written) {
        List<Placed> all = pending();
        all.removeIf(x -> same(x, asked));
        if (!all.contains(written)) all.add(written);
        save(all);
    }

    /** The same record: its zone and its id, or, while its id has not come back, its name and its value. */
    private static boolean same(Placed a, Placed b) {
        return a.zoneId().equals(b.zoneId()) && a.recordId().equals(b.recordId())
                && (!a.recordId().isEmpty() || (a.name().equals(b.name()) && a.value().equals(b.value())));
    }

    private static void save(List<Placed> all) {
        JSONArray a = new JSONArray();
        for (Placed p : all) a.put(p.json());
        SitePhp.settings.set(PENDING, all.isEmpty() ? "" : a.toString());
    }
}
