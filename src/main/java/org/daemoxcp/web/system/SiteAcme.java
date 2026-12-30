package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.Translated;
import org.daemoxcp.web.security.PemTls;
import org.daemoxcp.web.util.Shell;
import org.daemoxcp.web.util.SmallFiles;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.GroupPrincipal;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * A site's certificate from Let's Encrypt, got and renewed by the panel (VHOST-OVERHAUL.md stage 4).
 *
 * <p>The order, step by step, each a value checked before the next:
 * <ol>
 * <li>root makes a new key (EC P-256) and its request ({@code openssl req}) for the site's name and aliases: the key in
 *     root's folder ({@code acme-keys}, 0700), the request where acme can read it and not write it
 *     ({@code acme-requests}, root:acme 0750);</li>
 * <li>acme.sh, as acme, signs the request in DNS manual mode (AcmeSh.order) and prints the TXT records it needs
 *     (AcmeOrder: only {@code _acme-challenge.<a name of the order>} and a challenge's value);</li>
 * <li>the panel writes them at Cloudflare itself, remembered at once (AcmeDns), and waits until the zone's name servers
 *     answer with them;</li>
 * <li>acme.sh finishes (AcmeSh.finish); the records go, whatever happened;</li>
 * <li>the chain is read as acme (AcmeSh.chain) and checked: the key root made, every name of the site, valid now,
 *     chained to a root the system trusts (SiteCertificateCheck);</li>
 * <li>installed by the one writer of a site's certificate (SiteCertificateInstall: nginx -t, put back if refused).</li>
 * </ol>
 * A key whose certificate acme.sh got but the install refused is kept: the next try installs that certificate without a
 * new order (Let's Encrypt allows five certificates a week for the same names).
 *
 * <p>Renewed by the panel: 10 minutes after each start and every 24 hours, a site whose certificate ends within 30 days;
 * a site whose last automatic try failed is tried again the next day, not at every start. One order at a time.
 */
public final class SiteAcme {

    private static final Logger LOGGER = Logger.getLogger(SiteAcme.class.getName());

    private SiteAcme() {}

    /** The panel's setting of a site: whether Let's Encrypt renews it, and its last try. */
    static final String KEY = "site_acme_";
    /** Root's folder of the keys made for an order (0700), and the requests' folder acme reads (root:acme 0750). */
    static Path keys = Path.of("/var/db/" + Product.SLUG + "/acme-keys");
    static Path requests = Path.of("/var/db/" + Product.SLUG + "/acme-requests");
    /** The orders' logs, root's (0700), the last {@link #KEPT_LOGS}. */
    static Path logs = Path.of("/var/db/" + Product.SLUG + "/acme-logs");
    static final int KEPT_LOGS = 30;
    /** A certificate is renewed when it ends within this many days. */
    public static final int RENEW_DAYS = 30;
    /** An automatic try that failed is not made again before this. */
    static final Duration AFTER_FAILURE = Duration.ofHours(20);
    static Supplier<Instant> clock = Instant::now;

    // ===================== a site's state =====================

    /**
     * Whether Let's Encrypt renews the site, and its last try: when, whether it went well, why not (in each language: the
     * page and the report of whoever reads it say it in theirs; null when it went well).
     */
    public record State(boolean on, String last, boolean ok, Translated why, boolean automatic) {
        static final State NONE = new State(false, "", true, null, false);
        JSONObject json() {
            return new JSONObject().put("on", on).put("last", last).put("ok", ok).put("why", why == null ? "" : why.json()).put("automatic", automatic);
        }
        static State of(String text) {
            if (text == null || text.isBlank()) return NONE;
            try {
                JSONObject o = new JSONObject(text);
                return new State(o.optBoolean("on", false), o.optString("last", ""), o.optBoolean("ok", true), Translated.kept(o.opt("why")),
                        o.optBoolean("automatic", false));
            } catch (Exception e) {
                return NONE;
            }
        }
    }

    public static State state(String site) {
        return State.of(SitePhp.settings.get(KEY + site));
    }

    static void save(String site, State s) {
        SitePhp.settings.set(KEY + site, s == null ? "" : s.json().toString());
    }

    /** True when Let's Encrypt renews the site's certificate. */
    public static boolean on(String site) {
        return state(site).on();
    }

    /** A certificate pasted on the site's page: the site's own, no longer renewed from Let's Encrypt. */
    public static void pasted(String site) {
        State s = state(site);
        if (s.on()) {
            save(site, new State(false, s.last(), s.ok(), s.why(), s.automatic()));
            LOGGER.info("[SiteAcme] " + site + ": a certificate pasted, Let's Encrypt no longer renews it");
        }
    }

    /** Let's Encrypt no longer renews the site (its certificate stays until it ends). */
    public static void stop(String site) {
        State s = state(site);
        save(site, new State(false, s.last(), s.ok(), s.why(), s.automatic()));
    }

    /** A site deleted: its state, its key and request, and acme.sh's folder of it, gone. */
    public static void forget(String site) {
        if (!VirtualHost.acceptableName(site)) return;
        save(site, null);
        try {
            Files.deleteIfExists(keys.resolve(site + ".key"));
            Files.deleteIfExists(requests.resolve(site + ".csr"));
        } catch (IOException e) {
            LOGGER.warning("[SiteAcme] " + site + "'s key or request not removed: " + e.getMessage());
        }
        AcmeSh.forget(site);
    }

    // ===================== the certificate in use =====================

    /** What the page says of the site's certificate in use: its end, the days left, its issuer, its names. */
    public record InUse(Instant notAfter, long daysLeft, String issuer, List<String> names) {}

    /** The site's certificate in use, the one its nginx file names, as its PEM text; "" when there is none readable. */
    public static String certificateInUse(String site) {
        return SiteConfig.certificate(site).text();
    }

    /** Whether the site's file names a certificate somebody wrote there: Let's Encrypt's would not be used, and none is asked. */
    static boolean another(String site) { return !SiteConfig.certificate(site).panels(); }

    /**
     * True when the two texts' first certificates are one and the same (their DER bytes): the site's form saved again
     * with the certificate it has (for its aliases) is not a pasted certificate, and Let's Encrypt goes on renewing it.
     * False when either holds no certificate. Pure.
     */
    public static boolean sameCertificate(String a, String b) {
        try {
            return java.util.Arrays.equals(PemTls.certificates(a).get(0).getEncoded(), PemTls.certificates(b).get(0).getEncoded());
        } catch (Exception e) {
            return false;
        }
    }

    /** The site's certificate in use, or null when there is none readable. */
    public static InUse inUse(String site) {
        try {
            String pem = certificateInUse(site);
            if (pem.isEmpty()) return null;
            X509Certificate c = PemTls.certificates(pem).get(0);
            Instant end = c.getNotAfter().toInstant();
            return new InUse(end, Duration.between(clock.get(), end).toDays(), issuer(c.getIssuerX500Principal().getName()), PemTls.names(c));
        } catch (Exception e) {
            return null;
        }
    }

    /** An issuer as the page says it: its organization and common name ("Let's Encrypt E7"), else the whole name. Pure. */
    static String issuer(String rfc2253) {
        String o = attribute(rfc2253, "O"), cn = attribute(rfc2253, "CN");
        String shown = (o + " " + cn).strip();
        return shown.isEmpty() ? rfc2253 : shown;
    }

    private static String attribute(String rfc2253, String name) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?:^|,)" + name + "=((?:[^,\\\\]|\\\\.)*)").matcher(rfc2253);
        return m.find() ? m.group(1).replace("\\", "") : "";
    }

    /** True when the site's certificate is to be renewed: none readable, or it ends within RENEW_DAYS. */
    static boolean due(String site) {
        InUse c = inUse(site);
        return c == null || c.notAfter().isBefore(clock.get().plus(Duration.ofDays(RENEW_DAYS)));
    }

    // ===================== one order =====================

    private static final Object TURN = new Object();
    private static volatile String running = null;
    static { RunningWork.watch(() -> running == null ? null : RunningWork.described("Let's Encrypt", running)); }

    /** The site whose certificate is being got now, or null. */
    public static String running() {
        return running;
    }

    /** The site's names, its own first, each once, lowercase. */
    static List<String> names(String site) throws IOException {
        Set<String> out = new LinkedHashSet<>();
        out.add(site.toLowerCase(Locale.ROOT));
        String aliases = SiteConfig.settings(site).aliases();
        if (aliases != null) for (String a : aliases.trim().split("[,\\s]+")) if (!a.isBlank()) out.add(a.toLowerCase(Locale.ROOT));
        return new ArrayList<>(out);
    }

    /**
     * The site's certificate got from Let's Encrypt and installed; from now on renewed by the panel. Null when done,
     * otherwise why not (the site's certificate of before stays). {@code automatic}: a renewal of the panel's own.
     */
    public static Translated issue(String site, boolean automatic, AcmeDns.Log log) {
        return issue(site, null, automatic, log);
    }

    /**
     * As {@link #issue(String, boolean, AcmeDns.Log)}, for the site with other aliases (VHOST-OVERHAUL.md stage 5): the
     * certificate for the site's name and these, installed with them, the aliases changed only then; null: its own.
     */
    public static Translated issue(String site, List<String> aliases, boolean automatic, AcmeDns.Log log) {
        synchronized (TURN) {
            running = site;
            Translated why;
            try {
                // In English: the panel's sentences are made in every language whatever the current one, so it only
                // decides the words from elsewhere in them (Cloudflare's, or the panel's words for a call to it that
                // failed), the same for every reader as acme.sh's are, and the job's log, English as every log.
                why = org.daemoxcp.web.i18n.I18n.inLanguage("en", () -> {
                    try {
                        return order(site, aliases, log);
                    } catch (IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                });
            } catch (RuntimeException e) {
                Throwable t = e instanceof java.io.UncheckedIOException u ? u.getCause() : e;
                why = Translated.words(t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage());
            } finally {
                running = null;
            }
            if (why != null) why = why.map(SiteAcme::sentence);
            // Switched on by an order asked by hand that installed its certificate: the site's certificate is then Let's
            // Encrypt's. Otherwise the state as it was: a failed first try leaves the site's own certificate, not renewed;
            // a renewal, or a try by hand on a site already renewed, leaves it on (stopped meanwhile: stays stopped).
            boolean on = (why == null && !automatic) || state(site).on();
            save(site, new State(on, clock.get().toString(), why == null, why, automatic));
            log.line(why == null ? "== DONE: " + site + " has its certificate from Let's Encrypt" : "== NOT DONE: " + why.english());
            LOGGER.info("[SiteAcme] " + site + (automatic ? " (renewal)" : "") + ": " + (why == null ? "certificate installed" : "not done: " + why.english()));
            return why;
        }
    }

    /**
     * A reason as the pages and the report show it, after a colon and with more text after it: ending with one full
     * stop. The panel's own sentences have theirs; acme.sh's words and an exception's do not. Never null: its only caller
     * gives a Translated's text, which never is (a planted fault, 06/12/2026, showed a check for null did nothing).
     */
    public static String sentence(String why) {
        String t = why.strip();
        return t.isEmpty() || t.endsWith(".") || t.endsWith("?") || t.endsWith("!") ? t : t + ".";
    }

    /**
     * What an order not done says at its end, in the language of the one who asked: why, then that the site keeps its
     * certificate, and where the log is.
     */
    public static String notIssued(Translated why, Path log) {
        return org.daemoxcp.web.i18n.I18n.tr("server.acme.notIssued", Map.of("why", sentence(why.here()), "log", String.valueOf(log)));
    }

    private static Translated order(String site, List<String> aliases, AcmeDns.Log log) throws IOException {
        if (!VirtualHost.acceptableName(site) || !VirtualHost.exists(site)) return Translated.of("server.acme.why.notSite", Map.of("site", site));
        SiteConfig.Certificate named = SiteConfig.certificate(site);
        if (!named.panels()) return Translated.of("server.acme.why.another", Map.of("path", String.valueOf(named.file())));
        List<String> names = names(site);
        if (aliases != null) {
            names = new ArrayList<>(List.of(site.toLowerCase(Locale.ROOT)));
            for (String a : aliases) if (!names.contains(a)) names.add(a);
        }
        Obtained got = obtain(site, names, log);
        return got.why() != null ? got.why() : install(site, got, aliases == null ? null : String.join(" ", aliases), log);
    }

    /**
     * A certificate got from Let's Encrypt for the names, checked as a value from outside, nothing installed: its key is
     * root's, in root's folder, until it is (or the site is forgotten). Why not otherwise.
     */
    public record Obtained(String leaf, String keyPem, String issuers, Translated why) {
        static Obtained refused(Translated why) {
            return new Obtained(null, null, null, why);
        }
    }

    /**
     * The certificate for a site about to be made, with the names it will have (VHOST-OVERHAUL.md stage 5): got as a
     * site's (one order at a time, in English, each reason a sentence), nothing installed and no state saved. The making
     * installs it with the site and then calls {@link #made}; a making that fails calls {@link #forget}.
     */
    public static Obtained obtainForNew(String site, List<String> names, AcmeDns.Log log) {
        synchronized (TURN) {
            running = site;
            Obtained got;
            try {
                got = org.daemoxcp.web.i18n.I18n.inLanguage("en", () -> {
                    try {
                        return obtain(site, names, log);
                    } catch (IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                });
            } catch (RuntimeException e) {
                Throwable t = e instanceof java.io.UncheckedIOException u ? u.getCause() : e;
                got = Obtained.refused(Translated.words(t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage()));
            } finally {
                running = null;
            }
            if (got.why() != null) got = Obtained.refused(got.why().map(SiteAcme::sentence));
            log.line(got.why() == null ? "== GOT: the certificate for " + String.join(", ", names) : "== NOT GOT: " + got.why().english());
            return got;
        }
    }

    /** A site made with a certificate of {@link #obtainForNew}: renewed by the panel from now on, the order's key gone. */
    public static void made(String site) throws IOException {
        // The state first: if it cannot be saved the making says so, and the key stays for a try by hand.
        save(site, new State(true, clock.get().toString(), true, null, false));
        Files.deleteIfExists(keys.resolve(site + ".key"));
        Files.deleteIfExists(requests.resolve(site + ".csr"));
        LOGGER.info("[SiteAcme] " + site + ": made with its certificate from Let's Encrypt, renewed by the panel");
    }

    /** The certificate for the names, as {@link Obtained} says; the site need not exist yet. */
    static Obtained obtain(String site, List<String> names, AcmeDns.Log log) throws IOException {
        if (!VirtualHost.acceptableName(site) || names.isEmpty() || !names.get(0).equals(site))
            return Obtained.refused(Translated.of("server.acme.why.notSite", Map.of("site", site)));
        if (!AcmeSh.installed()) return Obtained.refused(Translated.of("server.acme.notInstalled"));
        for (String n : names) if (!PemTls.dnsName(n)) return Obtained.refused(Translated.of("server.acme.badName", Map.of("name", n)));
        // No subject for a name over 64 characters (newKeyAndRequest): acme.sh then takes the request's first name as its
        // subject and the rest as the other names, with cut, which gives back the only name when there is one: the name
        // asked twice, the same challenge answered twice, the order refused (acme.sh 3.1.6, measured on Pebble 05/12/2026).
        if (names.size() == 1 && site.length() > 64) return Obtained.refused(Translated.of("server.acme.longSingleName", Map.of("site", site)));
        log.line("== Let's Encrypt for " + String.join(", ", names));
        Map<String, AcmeDns.Zone> zones;
        try {
            zones = AcmeDns.zones(names);
        } catch (AcmeDns.Refused e) {
            return Obtained.refused(e.why);
        }
        for (Map.Entry<String, AcmeDns.Zone> z : zones.entrySet())
            log.line(z.getKey() + ": zone " + z.getValue().zoneName() + " (Cloudflare account \"" + z.getValue().accountLabel() + "\")");
        folders();
        AcmeDns.removeLeftovers(log);
        Path key = keys.resolve(site + ".key");

        // A certificate acme.sh got for the key of an order whose install was refused: installed without a new order.
        if (SmallFiles.regular(key)) {
            String chain = AcmeSh.chain(site);
            String keyPem = SmallFiles.read(key, 64 << 10);
            if (chain != null && keyPem != null && SiteCertificateCheck.problems(site, aliasesOf(names), first(chain), keyPem, rest(chain), clock.get()) == null) {
                log.line("acme.sh already has a certificate for the key of the last order: installed without a new order");
                return checked(site, chain, keyPem, names, log);
            }
        }

        log.line("a new key and its request, made by root");
        Translated made = newKeyAndRequest(site, names);
        if (made != null) return Obtained.refused(made);
        Translated notIssued = order(site, names, zones, log);
        String chain = notIssued == null ? AcmeSh.chain(site) : null;
        if (chain == null) {
            // No certificate for this key the panel can read: the key and its request go. Only an install refused keeps
            // them, for the next try without a new order.
            Files.deleteIfExists(key);
            Files.deleteIfExists(requests.resolve(site + ".csr"));
            return Obtained.refused(notIssued != null ? notIssued : Translated.of("server.acme.why.chainNotRead"));
        }
        String keyPem = SmallFiles.read(key, 64 << 10);
        if (keyPem == null) return Obtained.refused(Translated.of("server.acme.why.keyGone"));
        return checked(site, chain, keyPem, names, log);
    }

    /**
     * acme.sh's part of an order, the key and its request made: the account made known, the order, the records written,
     * seen and removed, acme.sh told to finish. Null once acme.sh holds the certificate; otherwise why not.
     */
    static Translated order(String site, List<String> names, Map<String, AcmeDns.Zone> zones, AcmeDns.Log log) {
        AcmeSh.Run account = AcmeSh.register();
        logOutput(log, account.output());
        if (!account.ok()) return Translated.of("server.acme.why.accountUnknown", Map.of("why", account.why(), "said", said(account.output())));
        AcmeSh.Run o = AcmeSh.order(requests.resolve(site + ".csr"));
        logOutput(log, o.output());
        if (o.ok()) {
            log.line("every name was still validated: issued at once");
        } else if (o.exit() == 3 && !o.timedOut() && !o.tooLong()) {
            List<AcmeOrder.Txt> records;
            try {
                records = AcmeOrder.records(o.output(), names);
            } catch (IllegalArgumentException e) {
                return Translated.of("server.acme.why.orderRefused", Map.of("why", String.valueOf(e.getMessage())));
            }
            if (records.isEmpty()) return Translated.of("server.acme.why.noRecords");
            List<AcmeDns.Placed> placed;
            try {
                placed = AcmeDns.place(records, zones, log);
            } catch (AcmeDns.Refused e) {
                return e.why;
            }
            try {
                Translated notSeen = AcmeDns.visible(placed, zones, log);
                if (notSeen != null) return notSeen;
                AcmeSh.Run f = AcmeSh.finish(site);
                logOutput(log, f.output());
                if (!f.ok()) return Translated.of("server.acme.why.leNotIssued", Map.of("why", f.why(), "said", said(f.output())));
            } finally {
                AcmeDns.remove(placed, log);
            }
        } else {
            return Translated.of("server.acme.why.orderFailed", Map.of("why", o.why(), "said", said(o.output())));
        }
        return null;
    }

    /** The chain checked as a value from outside: the site's names, its key, valid now, chained to a trusted root. */
    static Obtained checked(String site, String chain, String keyPem, List<String> names, AcmeDns.Log log) {
        String leaf = first(chain), issuers = rest(chain);
        if (leaf == null) return Obtained.refused(Translated.of("server.acme.why.chainEmpty"));
        Instant at = clock.get();
        Translated bad = Translated.each(() -> SiteCertificateCheck.problems(site, aliasesOf(names), leaf, keyPem, issuers, at));
        if (bad != null) return Obtained.refused(Translated.of("server.acme.why.notFit", Map.of("why", bad)));
        Translated untrusted = Translated.each(() -> SiteCertificateCheck.untrusted(leaf, issuers, at));
        if (untrusted != null) return Obtained.refused(untrusted);
        log.line("the certificate checked: the key root made, every name, valid now, chained to a root the system trusts");
        return new Obtained(leaf, keyPem, issuers, null);
    }

    /**
     * A checked certificate installed on the site, with these aliases (null: its own); the order's key and request
     * removed once installed.
     */
    static Translated install(String site, Obtained got, String aliases, AcmeDns.Log log) throws IOException {
        SiteCertificateInstall.Outcome o = SiteCertificateInstall.install(site, got.leaf(), got.keyPem(), got.issuers(), aliases);
        if (!o.ok() && SiteConfig.noPlace(o.why()) != null) return SiteConfig.noPlace(o.why());
        if (!o.ok()) return Translated.of("server.acme.why.installRefused", Map.of("why", org.daemoxcp.web.webserver.SSLWebServer.withoutPaths(o.why())));
        Files.deleteIfExists(keys.resolve(site + ".key"));
        Files.deleteIfExists(requests.resolve(site + ".csr"));
        InUse now = inUse(site);
        log.line("installed, nginx reloaded" + (now == null ? "" : ": valid until " + now.notAfter()));
        return null;
    }

    /** The first certificate of a chain, or null. Pure. */
    static String first(String chain) {
        List<String> b = SiteChain.blocks(chain);
        return b.isEmpty() ? null : b.get(0);
    }

    /** The chain after the first certificate ("" when none). Pure. */
    static String rest(String chain) {
        List<String> b = SiteChain.blocks(chain);
        return b.size() < 2 ? "" : String.join("", b.subList(1, b.size()));
    }

    private static String aliasesOf(List<String> names) {
        return String.join(" ", names.subList(1, names.size()));
    }

    /** acme.sh's lines in the log, each without its date. */
    private static void logOutput(AcmeDns.Log log, String output) {
        for (String l : output.split("\n")) {
            String t = l.replaceFirst("^\\[[^]]{0,60}\\]\\s*", "").strip();
            if (!t.isEmpty()) log.line("  acme.sh: " + (t.length() > 300 ? t.substring(0, 300) + "..." : t));
        }
    }

    /** The {@code "detail"} of an ACME error acme.sh printed. */
    private static final java.util.regex.Pattern DETAIL = java.util.regex.Pattern.compile("\"detail\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.){1,400})\"");
    /** acme.sh's line for a name the server did not validate, with the server's words (acme.sh 3.1, issue()). */
    private static final java.util.regex.Pattern NOT_VALIDATED = java.util.regex.Pattern.compile(
            "([A-Za-z0-9.*_-]{1,253}): Invalid status[.,] Verification error(?: details)?: ([^\\n]{1,400})");

    /**
     * What acme.sh's output says of a failure, for the page: the server's own words, the {@code "detail"} of its ACME
     * error or why it did not validate a name, when it gave them; otherwise acme.sh's last line other than its own
     * advice (its pointer to its log file, its words on the manual mode, said after every failure); "" when none. Pure.
     */
    static String said(String output) {
        String text = output == null ? "" : output;
        java.util.regex.Matcher d = DETAIL.matcher(text);
        String t = "";
        if (d.find()) t = d.group(1).replace("\\\"", "\"");   // the error's own; subproblems follow it
        if (t.isEmpty()) {
            java.util.regex.Matcher v = NOT_VALIDATED.matcher(text);
            if (v.find()) t = v.group(1) + ": " + v.group(2).strip();
        }
        if (t.isEmpty()) {
            String[] l = text.strip().split("\n");
            for (int i = l.length - 1; i >= 0 && t.isEmpty(); i--) {
                String x = l[i].replaceFirst("^\\[[^]]{0,60}\\]\\s*", "").strip();
                if (!x.startsWith("Please check log file") && !x.startsWith("The dns manual mode can not renew automatically")
                        && !x.startsWith("It seems that you are using dns manual mode")) t = x;
            }
        }
        t = t.replaceAll("[^\\x20-\\x7E]", "?");
        return t.isEmpty() ? "" : " (" + (t.length() > 200 ? t.substring(0, 200) + "..." : t) + ")";
    }

    /**
     * The key (EC P-256, made by openssl as root in root's folder) and its request for the names: null when both are
     * there, otherwise why not. The site's name is the request's subject when it fits one (64 characters); every name
     * is in its subjectAltName.
     */
    static Translated newKeyAndRequest(String site, List<String> names) throws IOException {
        // A key made by a job stopped before its end (a kill, a power cut) stayed in its work folder: removed.
        AtomicReplace.removeLeftoverFolders(keys, java.util.regex.Pattern.compile("new\\.[0-9]{1,20}"), java.time.Instant.now());
        Path work = Files.createTempDirectory(keys, "new.");
        try {
            Path k = work.resolve("key.pem"), r = work.resolve("request.pem");
            StringBuilder san = new StringBuilder("subjectAltName=");
            for (int i = 0; i < names.size(); i++) san.append(i == 0 ? "" : ",").append("DNS:").append(names.get(i));
            Shell.Result res = Shell.run(Duration.ofSeconds(60), "/usr/bin/openssl", "req", "-new", "-newkey", "ec",
                    "-pkeyopt", "ec_paramgen_curve:P-256", "-nodes", "-keyout", k.toString(), "-out", r.toString(),
                    "-subj", site.length() <= 64 ? "/CN=" + site : "/", "-addext", san.toString());
            if (!res.success() || !SmallFiles.regular(k) || !SmallFiles.regular(r)) return Translated.of("server.acme.why.keyNotMade", Map.of("why", res.outputTrim()));
            Files.setPosixFilePermissions(k, PosixFilePermissions.fromString("rw-------"));
            Files.move(k, keys.resolve(site + ".key"), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            String request = SmallFiles.read(r, 64 << 10);
            if (request == null || !request.contains("-----BEGIN CERTIFICATE REQUEST-----")) return Translated.of("server.acme.why.requestNotMade");
            AtomicReplace.text(requests.resolve(site + ".csr"), request, "rw-r-----");
            return null;
        } finally {
            try (var s = Files.list(work)) {
                for (Path p : s.toList()) Files.deleteIfExists(p);
            }
            Files.deleteIfExists(work);
        }
    }

    /**
     * Root's folders: the keys' (root:wheel 0700) and the logs' (0700), the requests' (root:acme 0750, acme reads the
     * request, never writes). A link or a file in their place is not a folder of root's: refused.
     */
    static void folders() throws IOException {
        folder(keys, "rwx------", null);
        folder(logs, "rwx------", null);
        folder(requests, "rwxr-x---", AcmeSh.USER);
    }

    private static void folder(Path p, String mode, String group) throws IOException {
        if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) Files.createDirectories(p);
        if (Files.isSymbolicLink(p) || !Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) throw new IOException(p + " is not a folder");
        PosixFileAttributeView v = Files.getFileAttributeView(p, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        var lookup = p.getFileSystem().getUserPrincipalLookupService();
        v.setOwner(lookup.lookupPrincipalByName("root"));
        GroupPrincipal g = lookup.lookupPrincipalByGroupName(group == null ? "wheel" : group);
        v.setGroup(g);
        v.setPermissions(PosixFilePermissions.fromString(mode));
    }

    // ===================== the log of an order =====================

    /** A new order's log file in root's folder, the oldest beyond KEPT_LOGS removed. */
    public static Path logFile(String id) {
        try {
            folder(logs, "rwx------", null);
            try (var s = Files.list(logs)) {
                List<Path> old = s.filter(p -> p.getFileName().toString().endsWith(".log")).sorted().toList();
                for (int i = 0; i < old.size() - (KEPT_LOGS - 1); i++) Files.deleteIfExists(old.get(i));
            }
        } catch (IOException e) {
            LOGGER.warning("[SiteAcme] the logs' folder: " + e.getMessage());
        }
        return logs.resolve(id + ".log");
    }

    /** A log that writes to the file and to {@code page}. */
    public static AcmeDns.Log log(Path file, java.util.function.Consumer<String> page) {
        return line -> {
            page.accept(line);
            JailJobLog.toDisk(file, Instant.now() + " " + line);
        };
    }

    // ===================== renewals =====================

    private static ScheduledExecutorService renewals;

    /**
     * At every start: the TXT records an order left behind removed (once the work part answers), and the renewals
     * scheduled: 10 minutes from now, then every 24 hours.
     */
    public static synchronized void ensureAtBoot() {
        if (renewals != null) return;
        cleanStale();
        renewals = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "acme-renewals");
            t.setDaemon(true);
            return t;
        });
        renewals.scheduleWithFixedDelay(SiteAcme::renewDue, 10, 24 * 60, TimeUnit.MINUTES);
    }

    /**
     * The order keys and requests no site needs, removed at every start (SITES-OUT-OF-ROOT.md stage 6c): of a name that
     * is not a site (a making stopped by a restart between its certificate and its end, a site deleted by hand), or that
     * are not an order's file (another name, a link, a folder; a link removed, never followed). The key of a site kept
     * for the next try (nginx refused its install) stays. Before any request: no order runs yet. What was removed.
     */
    static List<String> cleanStale() {
        List<String> removed = new ArrayList<>();
        for (Path dir : List.of(keys, requests)) {
            String suffix = dir == keys ? ".key" : ".csr";
            if (!Files.isDirectory(dir, java.nio.file.LinkOption.NOFOLLOW_LINKS)) continue;
            List<Path> entries;
            try (java.util.stream.Stream<Path> s = Files.list(dir)) {
                entries = s.toList();
            } catch (IOException e) {
                LOGGER.warning("[SiteAcme] " + dir + " not read at start: " + e.getMessage());
                continue;
            }
            for (Path p : entries) {
                String name = p.getFileName().toString();
                String site = name.endsWith(suffix) ? name.substring(0, name.length() - suffix.length()) : "";
                if (VirtualHost.exists(site) && Files.isRegularFile(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)) continue;
                try {
                    if (Files.isDirectory(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)) SiteMaking.removeTree(p);
                    else Files.deleteIfExists(p);
                    removed.add(dir.getFileName() + "/" + name);
                } catch (IOException e) {
                    LOGGER.warning("[SiteAcme] " + p + " not removed at start: " + e.getMessage());
                }
            }
        }
        if (!removed.isEmpty()) LOGGER.info("[SiteAcme] removed at start, no site needs them: " + removed);
        return removed;
    }

    /** The sites Let's Encrypt renews whose certificate is due, each renewed in turn; never an error of its own. */
    static List<String> renewDue() {
        List<String> done = new ArrayList<>();
        try {
            // A restart scheduled, or its state not known: the panel changes nothing until it happens, at Cloudflare
            // either (restart-scheduled-read-only, as Access). The next round, after the restart, does it.
            if (restartAhead()) {
                LOGGER.info("[SiteAcme] the renewals wait: a restart is scheduled, or whether one is is not known");
                return done;
            }
            AcmeLog.ensureQuietly();   // acme.sh removed or put back by hand: its log's rotation follows within a day
            List<String> sites = new ArrayList<>();
            for (String site : VirtualHost.inventory()) if (on(site) && !another(site) && due(site) && !failedRecently(site)) sites.add(site);
            String id = "renewals-" + System.currentTimeMillis();
            Path file = null;
            AcmeDns.Log log = null;
            if (!AcmeDns.pending().isEmpty() || !sites.isEmpty()) {
                file = logFile(id);
                log = log(file, l -> { });
                AcmeDns.removeLeftovers(log);
            }
            for (String site : sites) {
                if (restartAhead()) break;
                if (issue(site, true, log) == null) done.add(site);
            }
            if (!restartAhead()) FtpServer.everyDay();
        } catch (Throwable e) {
            // Throwable, not Exception: what leaves a periodic task stops all its later runs (PeriodicTasksTest).
            LOGGER.log(java.util.logging.Level.WARNING, "[SiteAcme] the renewals: " + e, e);
        }
        return done;
    }

    private static boolean restartAhead() {
        return RestartLock.ahead();
    }

    /** True when the last try was automatic, failed, and less than AFTER_FAILURE ago. */
    static boolean failedRecently(String site) {
        State s = state(site);
        if (s.ok() || !s.automatic() || s.last().isEmpty()) return false;
        try {
            return Instant.parse(s.last()).plus(AFTER_FAILURE).isAfter(clock.get());
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * For the report: each site whose certificate ends within {@code withinDays}, has ended, cannot be read, or whose
     * last Let's Encrypt try failed; with a line of text in the report's language.
     */
    public static org.json.JSONArray reportLines(int withinDays) {
        org.json.JSONArray out = new org.json.JSONArray();
        try {
            for (String site : VirtualHost.inventory()) {
                InUse c = inUse(site);
                State s = state(site);
                boolean renewed = s.on() && !another(site), failed = renewed && !s.ok();
                if (c != null && c.daysLeft() >= withinDays && !failed) continue;
                JSONObject o = new JSONObject().put("site", site).put("letsEncrypt", renewed).put("lastOk", !failed).put("why", s.why() == null ? "" : s.why().here());
                String text;
                if (c == null) text = org.daemoxcp.web.i18n.I18n.tr("server.report.site.unreadable");
                else {
                    o.put("days", c.daysLeft()).put("expired", c.notAfter().isBefore(clock.get()));
                    text = org.daemoxcp.web.i18n.I18n.tr("server.report.site.line", Map.of("date", c.notAfter().toString(), "n", String.valueOf(c.daysLeft()),
                            "source", org.daemoxcp.web.i18n.I18n.tr(renewed ? "server.report.site.le" : "server.report.site.notRenewed")));
                }
                if (failed) text += " " + org.daemoxcp.web.i18n.I18n.tr("server.report.site.lastFailed", Map.of("why", ReportData.shorten(s.why() == null ? "" : s.why().here(), 200)));
                out.put(o.put("text", text));
            }
        } catch (Exception e) {
            LOGGER.warning("[SiteAcme] the certificates for the report: " + e.getMessage());
        }
        return out;
    }
}
