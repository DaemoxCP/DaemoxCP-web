package org.daemoxcp.web.system;

import org.daemoxcp.web.handlers.kafka.KafkaJob;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.i18n.Translated;
import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * A site's certificate card (VHOST-OVERHAUL.md stage 4): the certificate in use (its end, its issuer, its names), whether
 * Let's Encrypt renews it and its last try; an order from Let's Encrypt, the renewals stopped, acme.sh's package. Root's:
 * the page (VhostCertificateApi) runs in the work part and asks root (SiteOps, SITES-OUT-OF-ROOT.md stage 6c); an order
 * and the package are jobs that run here, in the request's language, the page following them; their logs are on disk too
 * (SiteAcme.logFile). Every line of the audit log is written here, with the request's administrator and address.
 */
public final class SiteCertificate {

    private static final Logger LOGGER = Logger.getLogger(SiteCertificate.class.getName());

    private SiteCertificate() {}

    /** The jobs, followed by the page. */
    static final Map<String, KafkaJob> jobs = new java.util.concurrent.ConcurrentHashMap<>();
    static { RunningWork.watch(() -> KafkaJob.firstRunning(jobs.values())); }

    /** A job as the page follows it; null when there is none of that id. */
    static JSONObject job(String id) {
        KafkaJob j = id == null ? null : jobs.get(id);
        return j == null ? null : j.toJson();
    }

    /** The Sites list: each site's certificate, its end and whether Let's Encrypt renews it (JSON null: none readable). */
    static JSONObject all() {
        JSONObject sites = new JSONObject();
        for (String site : VirtualHost.inventory()) {
            JSONObject c = inUse(site);
            sites.put(site, c == null ? JSONObject.NULL : c);
        }
        return sites;
    }

    /** What the page shows of the site's certificate. */
    static JSONObject answer(String domain) {
        JSONObject r = new JSONObject().put("success", true).put("domain", domain);
        r.put("certificate", inUse(domain));
        SiteAcme.State s = SiteAcme.state(domain);
        SiteConfig.Certificate named = SiteConfig.certificate(domain);
        if (!named.panels()) r.put("another", String.valueOf(named.file()));
        r.put("letsEncrypt", s.on() && named.panels()).put("acmeInstalled", AcmeSh.installed()).put("renewDays", SiteAcme.RENEW_DAYS)
                .put("last", new JSONObject().put("at", s.last()).put("ok", s.ok()).put("why", s.why() == null ? "" : s.why().here()).put("automatic", s.automatic()))
                .put("running", domain.equals(SiteAcme.running()));
        return r;
    }

    /** The certificate in use, for the page and the Sites list: null when none is readable. */
    public static JSONObject inUse(String domain) {
        SiteAcme.InUse c = SiteAcme.inUse(domain);
        if (c == null) return null;
        return new JSONObject().put("notAfter", c.notAfter().toString()).put("daysLeft", c.daysLeft()).put("issuer", c.issuer())
                .put("names", new JSONArray(c.names())).put("letsEncrypt", SiteAcme.on(domain) && !SiteAcme.another(domain));
    }

    /** No longer renewed (the certificate stays until it ends): the card as it is now, with its line. */
    static JSONObject stop(String domain, String who, String ip) {
        SiteAcme.stop(domain);
        audit(who, "ACME_STOPPED", "site=" + domain, null, ip);
        return answer(domain).put("message", I18n.tr("server.acme.stopped"));
    }

    /** The order itself: SiteAcme.issue, by a person (not automatic). */
    interface Order { Translated run(String domain, java.util.List<String> aliases, AcmeDns.Log log) throws Exception; }

    /** The tests put another here, and never reach Let's Encrypt. */
    static volatile Order order = (domain, aliases, log) -> SiteAcme.issue(domain, aliases, false, log);

    /**
     * The order started as a job, or why not (acme.sh missing, another order running). {@code aliases}: the site with
     * other aliases (the site's form saved with an alias its certificate does not cover, UpdateVhost), installed with
     * them; null its own.
     */
    public static JSONObject issue(String domain, java.util.List<String> aliases, String who, String ip) {
        JSONObject r = new JSONObject();
        if (!AcmeSh.installed()) return r.put("success", false).put("error", I18n.tr("server.acme.notInstalled"));
        String other = SiteAcme.running();
        if (other != null) return r.put("success", false).put("error", I18n.tr("server.acme.busy", Map.of("site", other)));
        String id = "acme-" + System.currentTimeMillis();
        KafkaJob j = new KafkaJob(id, "acme_issue", I18n.tr("server.acme.jobTitle", Map.of("site", domain)));
        jobs.put(id, j);
        Path file = SiteAcme.logFile(id);
        try {
            new Thread(I18n.withCurrent(() -> {
                j.status = "running";
                Translated why;
                try {
                    why = order.run(domain, aliases, SiteAcme.log(file, j::appendLog));
                } catch (Exception e) {
                    // The kind of error on the page, its text in the log (rule r19).
                    LOGGER.log(Level.WARNING, "Certificate order of " + domain + " failed", e);
                    why = Translated.of("server.acme.why.error", Map.of("why", e.getClass().getSimpleName()));
                }
                j.status = why == null ? "completed" : "error";
                j.result = new JSONObject().put("success", why == null).put("message", why == null
                        ? I18n.tr("server.acme.issued", Map.of("site", domain))
                        : SiteAcme.notIssued(why, file));
                if (why != null) j.errorMessage = j.result.getString("message");
                audit(who, "ACME_ISSUED", "site=" + domain + (aliases == null ? "" : " aliases=" + String.join(",", aliases)), why == null ? null : why.english(), ip);
                j.endTime = System.currentTimeMillis();
            }), id).start();
        } catch (RuntimeException | Error e) {
            jobs.remove(id);
            throw e;
        }
        return r.put("success", true).put("jobId", id).put("async", true);
    }

    /** acme.sh's package installed by pkg; the tests put another here, and never install a package. */
    static volatile java.util.function.Supplier<org.daemoxcp.web.util.Shell.Result> pkgInstall = () -> org.daemoxcp.web.util.Shell.runWithEnvironment(
            Duration.ofMinutes(10), Map.of("ASSUME_ALWAYS_YES", "yes", "PATH", org.daemoxcp.web.util.Shell.fullPath()), "/usr/sbin/pkg", "install", "-y", AcmeSh.PACKAGE);

    /** acme.sh's package installed, with the package turn: a job the page follows. */
    static JSONObject installAcme(String who, String ip) {
        JSONObject r = new JSONObject();
        if (AcmeSh.installed()) return r.put("success", true).put("message", I18n.tr("server.acme.installed"));
        String id = "acme-install-" + System.currentTimeMillis();
        String label = I18n.tr("server.acme.installLabel");
        String busy = PackageQueue.take(id, label);
        if (busy != null) return r.put("success", false).put("error", busy);
        KafkaJob j = new KafkaJob(id, "acme_install", label);
        jobs.put(id, j);
        Path file = SiteAcme.logFile(id);
        PackageQueue.start(id, id, I18n.withCurrent(() -> {
            j.status = "running";
            Translated why;
            try {
                j.appendLog("pkg install -y " + AcmeSh.PACKAGE);
                org.daemoxcp.web.util.Shell.Result p = pkgInstall.get();
                AcmeDns.Log log = SiteAcme.log(file, j::appendLog);
                for (String l : p.output().split("\n")) if (!l.isBlank()) log.line(l);
                why = AcmeSh.installed() ? null : Translated.of("server.acme.why.pkgExit", Map.of("package", AcmeSh.PACKAGE, "code", p.exitCode()));
                if (why == null) org.daemoxcp.web.system.AcmeLog.ensureQuietly();   // its log rotated from the first order
            } catch (Exception e) {
                LOGGER.log(Level.WARNING, "acme.sh not installed", e);
                why = Translated.of("server.acme.why.error", Map.of("why", e.getClass().getSimpleName()));
            }
            j.status = why == null ? "completed" : "error";
            j.result = new JSONObject().put("success", why == null)
                    .put("message", why == null ? I18n.tr("server.acme.installed") : I18n.tr("server.acme.notInstalledWhy", Map.of("why", why.here())));
            if (why != null) j.errorMessage = j.result.getString("message");
            audit(who, "ACME_INSTALLED", "package=" + AcmeSh.PACKAGE, why == null ? null : why.english(), ip);
            j.endTime = System.currentTimeMillis();
        }));
        return r.put("success", true).put("jobId", id).put("async", true);
    }

    static void audit(String who, String action, String what, String why, String ip) {
        org.daemoxcp.web.security.AuthStore.audit(who == null ? "" : who, action, what + " success=" + (why == null)
                + (why == null ? "" : " why=" + (why.length() > 160 ? why.substring(0, 160) : why)), ip == null ? "" : ip);
    }
}
