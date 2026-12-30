package org.daemoxcp.web.system;

import org.daemoxcp.web.handlers.kafka.KafkaJob;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.util.DiskCopy;
import org.daemoxcp.web.webserver.SSLWebServer;
import org.daemoxcp.web.webserver.SecurityUtils;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * A new site (VHOST-OVERHAUL.md stage 5), made by root: the page (CreateVhost) runs in the work part and asks root
 * (SiteOps, SITES-OUT-OF-ROOT.md stage 6c). Everything that can be checked without the network is checked before
 * anything is written (the name, the aliases, the certificate pasted or the parent's, acme.sh for Let's Encrypt, the PHP
 * asked for), then the making is a job here that the page follows: Let's Encrypt's certificate first when it is the
 * source (nothing made until it is got), the folders, the certificate's files, the file drawn and tested, the site's user
 * and its PHP; any failure undoes all of it, nothing left live. Its line is written here, with the request's
 * administrator and address.
 */
public final class SiteMaking {
    private static final Logger LOGGER = Logger.getLogger(SiteMaking.class.getName());

    private SiteMaking() {}

    /** The makings, followed by the page. */
    static final Map<String, KafkaJob> jobs = new java.util.concurrent.ConcurrentHashMap<>();
    static { RunningWork.watch(() -> KafkaJob.firstRunning(jobs.values())); }
    /** The names being made or deleted now (VirtualHost.busy): a making of a name being made or deleted is refused. */
    static final Set<String> making = VirtualHost.busy;
    /** A making's id is its time and this number: two makings started in the same millisecond keep their own job. */
    private static final java.util.concurrent.atomic.AtomicLong SEQUENCE = new java.util.concurrent.atomic.AtomicLong();

    /** The making itself ({@link #make}); a test puts its own in its place to follow a job to its end. */
    interface Maker { JSONObject make(Asked a, KafkaJob j) throws IOException; }
    static volatile Maker maker = SiteMaking::make;

    /** What a making was asked with, checked. */
    record Asked(String domain, String aliases, boolean letsEncrypt, String certificate, String key, String chain, String php,
                 JSONObject request, String who, String ip) {
        List<String> names() {
            Set<String> out = new LinkedHashSet<>();
            out.add(domain);
            if (!aliases.isEmpty()) for (String a : aliases.split(" ")) out.add(a);
            return new ArrayList<>(out);
        }
    }

    /** A refusal of the page's request in the pages' shape (PAGES-SHAPE.md): {"success": false, "error"}, with its status. */
    private static VirtualHost.Reply refused(int status, String text) {
        return new VirtualHost.Reply(status, new JSONObject().put("success", false).put("error", text));
    }

    /**
     * A making asked for (the page's request as it came: only the fields read here count, each checked), then started
     * as a job the page follows; the page's status and answer.
     */
    static VirtualHost.Reply start(JSONObject request, String who, String ip) {
        String domain = request.optString("domain", "");
        String aliases = request.optString("aliases", "");
        String certificate = request.optString("certificate", "");
        String certificateKey = request.optString("certificateKey", "");
        String caCertificate = request.optString("caCertificate", "");
        String parentKeyFrom = request.optString("parentKeyFrom", "");
        // The certificate's source: Let's Encrypt through Cloudflare's DNS, or a certificate given (pasted, or the
        // parent site's, whose key the server copies). The PHP: "default" unless another choice is asked.
        String source = request.optString("source", "certificate");
        String phpChoice = request.optString("phpChoice", "default");

        if (!source.equals("certificate") && !source.equals("letsencrypt")) {
            return refused(400, I18n.tr("server.common.badRequest"));
        }
        boolean letsEncrypt = source.equals("letsencrypt");

        // Check if required fields are provided (the key, or the parent site whose key the server copies)
        if (domain.isEmpty() || !letsEncrypt && (certificate.isEmpty() || (certificateKey.isEmpty() && parentKeyFrom.isEmpty()))) {
            return refused(400, I18n.tr("server.common.missingData"));
        }

        // SECURITY: Validate domain format to prevent command injection; a full domain name, never one of the panel's
        // own entries in its folder (VirtualHost.newSiteName).
        if (!SecurityUtils.isValidDomain(domain) || !VirtualHost.newSiteName(domain)) {
            return refused(400, I18n.tr("server.vhost.domainInvalid"));
        }
        String safeDomain = domain.toLowerCase(Locale.ROOT);

        // A site that is already there is not created again: its certificate and key were written over the live
        // site's before the script refused the existing configuration (28/11/2026).
        if (VirtualHost.exists(safeDomain)
                || Files.exists(VirtualHost.vhostsFolder().resolve(safeDomain + ".conf"), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            return refused(409, I18n.tr("server.vhost.alreadyExists"));
        }

        // The aliases: each a host name, refused otherwise (VirtualHost.aliases).
        VirtualHost.Aliases given = VirtualHost.aliases(safeDomain, aliases);
        if (given.refused() != null) {
            return refused(400, I18n.tr("server.vhost.aliasInvalid", Map.of("alias", given.refused())));
        }
        String safeAliases = given.text();

        if (letsEncrypt) {
            // What can be known before the network: acme.sh there, not a single name over 64 characters (SiteAcme).
            // Every name is one Let's Encrypt can be asked for already: the site's by newSiteName (stricter than
            // PemTls.dnsName), the aliases by VirtualHost.aliases (PemTls.dnsName itself). The zones at Cloudflare: in the job.
            if (!AcmeSh.installed()) {
                return refused(400, I18n.tr("server.acme.notInstalled"));
            }
            if (given.names().isEmpty() && safeDomain.length() > 64) {
                return refused(400, I18n.tr("server.acme.longSingleName", Map.of("site", safeDomain)));
            }
            certificate = certificateKey = caCertificate = "";
        } else {
            // The parent site's key, copied here: the page never receives it (VhostParentCertificates). Only a real
            // site of the panel that is a parent of this one.
            if (certificateKey.isEmpty()) {
                // The parent's name as it came: one with a space at its edge is refused, never cleaned (rule r4).
                String parent = parentKeyFrom.toLowerCase(Locale.ROOT);
                java.nio.file.Path parentKey = VirtualHost.sslFolder(parent).resolve(parent + ".key");
                // Opened without following a link, only a regular file, at most a certificate's size (SmallFiles, F68):
                // the parent site's ssl/ is in its jail, whose root may swap the key for a link between a check and a read.
                String parentKeyText = SecurityUtils.isValidDomain(parent) && safeDomain.endsWith("." + parent)
                        && VirtualHost.exists(parent)
                        ? org.daemoxcp.web.util.SmallFiles.read(parentKey, org.daemoxcp.web.util.SmallFiles.CERTIFICATE) : null;
                if (parentKeyText == null) {
                    return refused(400, I18n.tr("server.vhost.parentKeyInvalid"));
                }
                certificateKey = parentKeyText;
            }

            // Normalize PEM certificates to fix newline issues
            certificate = SSLWebServer.normalizePEM(certificate);
            certificateKey = SSLWebServer.normalizePEM(certificateKey);
            if (!caCertificate.isEmpty()) {
                caCertificate = SSLWebServer.normalizePEM(caCertificate);
            }

            // Validate PEM format
            if (!isValidPEM(certificate, "CERTIFICATE")) {
                return refused(400, I18n.tr("server.vhost.certInvalid"));
            }
            if (!isValidPEM(certificateKey, "PRIVATE KEY")) {
                return refused(400, I18n.tr("server.vhost.keyInvalid"));
            }
            if (!caCertificate.isEmpty() && !isValidPEM(caCertificate, "CERTIFICATE")) {
                return refused(400, I18n.tr("server.vhost.caInvalid"));
            }

            // The certificate for this site's name and aliases, valid now, its key its own: checked before anything is
            // written (SiteCertificateCheck; until 01/12/2026 nginx found out after the files were there).
            String certProblems = SiteCertificateCheck.problems(safeDomain, safeAliases, certificate, certificateKey, caCertificate, java.time.Instant.now());
            if (certProblems != null) {
                return refused(400, I18n.tr("server.vhost.certNotFit", java.util.Map.of("why", certProblems)));
            }
        }

        // Cloudflare's record for a custom address: the address checked now, before anything is made (until stage 5 it
        // was checked after the site was made, the record then refused).
        if (request.optBoolean("cfAutoDns", false) && !request.optBoolean("cfSameIp", true)
                && SubdomainDns.publicAddress(request.optString("cfCustomContent", "")) == null) {
            return refused(400, I18n.tr("server.vhost.cf.badIpRefused"));
        }

        // The PHP asked for: one the form offers, its PHP there.
        boolean phpOffered = false;
        for (Map<String, Object> o : SitePhp.options())
            if (phpChoice.equals(o.get("value")) && Boolean.TRUE.equals(o.get("ready"))) phpOffered = true;
        if (!phpOffered) {
            return refused(400, I18n.tr("server.sitePhp.badChoice"));
        }

        if (!making.add(safeDomain)) {
            return refused(409, I18n.tr("server.vhost.busy"));
        }
        // From here the name is this making's until its job ends, or until this request ends when no job starts.
        String id = "site-make-" + System.currentTimeMillis() + "-" + SEQUENCE.incrementAndGet();
        boolean started = false;
        try {
            // Checked again now that the name is ours: a making of it that ended after the first check made it.
            if (VirtualHost.exists(safeDomain)
                    || Files.exists(VirtualHost.vhostsFolder().resolve(safeDomain + ".conf"), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                return refused(409, I18n.tr("server.vhost.alreadyExists"));
            }
            Asked asked = new Asked(safeDomain, safeAliases, letsEncrypt, certificate, certificateKey, caCertificate, phpChoice, request, who, ip);
            KafkaJob j = new KafkaJob(id, "site_make", I18n.tr("server.vhost.makeJobTitle", Map.of("site", safeDomain)));
            jobs.put(id, j);
            new Thread(I18n.withCurrent(() -> run(asked, j)), id).start();
            started = true;
        } finally {
            if (!started) {
                jobs.remove(id);
                making.remove(safeDomain);
            }
        }
        return new VirtualHost.Reply(200, new JSONObject().put("success", true).put("jobId", id).put("async", true));
    }

    /** A making as the page follows it ({@code ?jobId=}); null when root has none of that id. */
    static JSONObject job(String id) {
        KafkaJob j = id == null ? null : jobs.get(id);
        return j == null ? null : j.toJson();
    }

    /** What the form offers ({@code ?form=1}): the PHP choices, the default one, whether acme.sh is installed. */
    static JSONObject form() {
        JSONArray php = new JSONArray();
        for (Map<String, Object> o : SitePhp.options()) php.put(new JSONObject(o));
        return new JSONObject().put("success", true).put("php", php).put("defaultPhp", PhpJails.defaultVersion())
                .put("acmeInstalled", AcmeSh.installed());
    }

    static void run(Asked a, KafkaJob j) {
        j.status = "running";
        JSONObject r;
        try {
            r = maker.make(a, j);
        } catch (Exception e) {
            LOGGER.log(Level.SEVERE, "Error making " + a.domain(), e);
            // The kind of error on the page, its text in the log (rule r19: a path, a file's name never on the page).
            r = new JSONObject().put("success", false).put("message", I18n.tr("server.vhost.createFailed",
                    Map.of("output", e.getClass().getSimpleName())));
        } finally {
            making.remove(a.domain());
        }
        j.result = r;
        j.status = r.optBoolean("success") ? "completed" : "error";
        if (!r.optBoolean("success")) j.errorMessage = r.optString("message");
        org.daemoxcp.web.security.AuthStore.audit(a.who() == null ? "" : a.who(), "SITE_CREATED", "site=" + a.domain()
                + " certificate=" + (a.letsEncrypt() ? "letsencrypt" : "given") + " php=" + a.php() + " success=" + r.optBoolean("success"),
                a.ip() == null ? "" : a.ip());
        j.endTime = System.currentTimeMillis();
    }

    /**
     * The making: Let's Encrypt's certificate first when asked (nothing is made until it is got), the folders, the
     * certificate's files, the file drawn and tested, the site's pages, its user and PHP; any failure undoes all of it.
     * Then the logs' rotation and the Cloudflare record (its failure said, the site kept: the record is not the site).
     */
    static JSONObject make(Asked a, KafkaJob j) throws IOException {
        String safeDomain = a.domain(), safeAliases = a.aliases();
        String certificate = a.certificate(), certificateKey = a.key(), caCertificate = a.chain();
        if (a.letsEncrypt()) {
            j.appendLog("Let's Encrypt: the certificate for " + String.join(", ", a.names()));
            Path file = SiteAcme.logFile(j.id);
            SiteAcme.Obtained got = SiteAcme.obtainForNew(safeDomain, a.names(), SiteAcme.log(file, j::appendLog));
            if (got.why() != null) {
                SiteAcme.forget(safeDomain);
                return new JSONObject().put("success", false).put("message", I18n.tr("server.vhost.leNotGot",
                        Map.of("why", got.why().here(), "log", String.valueOf(file))));
            }
            certificate = got.leaf();
            certificateKey = got.keyPem();
            caCertificate = got.issuers();
        }

        // Write certificates directly from Java (not via shell arguments!)
        // The sites' folder (/home/panel, as the nginx configuration's paths), from VirtualHost: a test moves it, so
        // a test that goes this far (a fault planted in a check above) writes in its own folder, not among the sites.
        String basePath = VirtualHost.sitesRoot().toString();
        String sslDir = basePath + "/" + safeDomain + "/ssl";

        LOGGER.info("Creating vhost directories at: " + basePath + "/" + safeDomain);
        j.appendLog("the site's folders in " + basePath + "/" + safeDomain);
        // A folder of a site deleted before (its files kept) is used again; one made now is taken away if this fails.
        boolean folderThere = Files.exists(Paths.get(basePath, safeDomain), java.nio.file.LinkOption.NOFOLLOW_LINKS);
        JSONObject r;
        try {
            r = makeSite(a, j, basePath, sslDir, folderThere, certificate, certificateKey, caCertificate);
        } catch (IOException | RuntimeException e) {
            // Something no step expected: undone all the same, as a step's failure is (and Let's Encrypt's key forgotten below).
            String undone = undoCreation(safeDomain, Paths.get(basePath, safeDomain), folderThere);
            LOGGER.log(Level.WARNING, "The new site " + safeDomain + " was not made: " + undone, e);
            // The kind of error on the page, its text in the log (rule r19: a path, a file's name never on the page).
            r = new JSONObject().put("success", false).put("message", I18n.tr("server.vhost.createFailed",
                    Map.of("output", e.getClass().getSimpleName())));
        }
        if (a.letsEncrypt()) {
            if (!r.optBoolean("success")) SiteAcme.forget(safeDomain);
            else {
                // The site is made and serves its certificate: a state that could not be saved is said, never a failure.
                try {
                    SiteAcme.made(safeDomain);
                } catch (IOException | RuntimeException e) {
                    LOGGER.log(Level.WARNING, "The new site " + safeDomain + " is made, Let's Encrypt's renewals not recorded", e);
                    r.put("message", r.optString("message") + " " + I18n.tr("server.acme.madeNotRecorded",
                            Map.of("why", e.getClass().getSimpleName())));
                }
            }
        }
        return r;
    }

    private static JSONObject makeSite(Asked a, KafkaJob j, String basePath, String sslDir, boolean folderThere,
                                       String certificate, String certificateKey, String caCertificate) throws IOException {
        String safeDomain = a.domain(), safeAliases = a.aliases();
        try {
            // Create directories
            Files.createDirectories(Paths.get(basePath + "/" + safeDomain));
            Files.createDirectories(Paths.get(sslDir));
            Files.createDirectories(Paths.get(basePath + "/" + safeDomain + "/public_html"));
            Files.createDirectories(Paths.get(basePath + "/" + safeDomain + "/logs"));
            Files.createDirectories(Paths.get(basePath + "/" + safeDomain + "/errors"));

            // ssl/ root's 0700 before the key is written: nobody else reaches it even for a moment (SiteKeys)
            SiteKeys.secureQuietly(Paths.get(basePath, safeDomain));

            // On the disk before the site's nginx file is written: with the power gone after it nginx would find them empty, and not start.
            Path certPath = Paths.get(sslDir + "/" + safeDomain + ".crt");
            Path keyPath = Paths.get(sslDir + "/" + safeDomain + ".key");

            LOGGER.info("Writing certificate to: " + certPath);
            DiskCopy.write(certPath, certificate.getBytes(StandardCharsets.UTF_8));

            LOGGER.info("Writing key to: " + keyPath);
            DiskCopy.write(keyPath, certificateKey.getBytes(StandardCharsets.UTF_8));

            // Write CA certificate if provided
            if (!caCertificate.isEmpty()) {
                Path caPath = Paths.get(sslDir + "/" + safeDomain + ".ca-bundle.crt");
                LOGGER.info("Writing CA bundle to: " + caPath);
                DiskCopy.write(caPath, caCertificate.getBytes(StandardCharsets.UTF_8));
            }

            // The certificate, the key and the chain root's only, ssl/ 0700 (SiteKeys): nginx's master reads them as root.
            SiteKeys.secureQuietly(Paths.get(basePath, safeDomain));
        } catch (IOException | RuntimeException e) {
            String undone = undoCreation(safeDomain, Paths.get(basePath, safeDomain), folderThere);
            LOGGER.log(Level.WARNING, "The new site " + safeDomain + " was not made (its files): " + undone, e);
            return new JSONObject().put("success", false).put("message", I18n.tr("server.vhost.createFailed",
                    Map.of("output", e.getClass().getSimpleName())));
        }

        // The site's nginx file drawn from its first settings (SiteConfig, VHOST-OVERHAUL.md stage 2): no shell script any
        // more; nginx -t checks it. Its PHP on the shared socket until isolation, just below, gives it its own pool and
        // reloads nginx (a site that cannot be isolated is taken away again).
        j.appendLog("the site's nginx file drawn and tested");
        SiteConfig.Outcome drawn = SiteConfig.write(safeDomain,
                new SiteConfig.Settings(safeAliases, 0, "production", null), false);
        if (!drawn.ok()) {
            // nginx refused the new file (or it was not drawn): the site taken away again, nothing left live.
            // Until 01/12/2026 the file stayed in nginx's folder: every later nginx -t failed, the same site could
            // not be made again, and nginx would not start after a reboot.
            String undone = undoCreation(safeDomain, Paths.get(basePath, safeDomain), folderThere);
            LOGGER.warning("The new site " + safeDomain + " was not made (" + drawn.why() + "): " + undone);
            return new JSONObject().put("success", false).put("message", I18n.tr("server.vhost.createFailed", Map.of("output", SSLWebServer.withoutPaths(drawn.why()))));
        }
        // The sample page and the error pages: written by root, never through a link the site's user left in
        // its folders (SitePages; until 28/11/2026 the script's "cat >" followed one, measured on the VM).
        List<String> pages = SitePages.writeMissing(Paths.get(basePath, safeDomain), safeDomain);
        if (!pages.isEmpty()) LOGGER.warning("The default pages of " + safeDomain + ": " + String.join("; ", pages));
        // The site is born isolated: a system user of its own, which owns the files and runs its PHP, the version asked
        // for. The owner's decision (28/11/2026): no site runs on the shared pool, where its PHP was www, nginx's user,
        // and read every other site. A site that cannot be isolated is taken away again.
        j.appendLog("the site's user and its PHP (" + a.php() + ")");
        JSONObject isolation = SiteUser.isolate(safeDomain, a.php());
        if (!isolation.optBoolean("success")) {
            String undone = undoCreation(safeDomain, Paths.get(basePath, safeDomain), folderThere);
            // The steps that did not finish: in the log with why (English), on the page with their own words.
            StringBuilder failed = new StringBuilder(), shown = new StringBuilder();
            JSONArray steps = isolation.optJSONArray("steps");
            for (int i = 0; steps != null && i < steps.length(); i++) {
                JSONObject s = steps.optJSONObject(i);
                if (s == null || s.optBoolean("ok", true)) continue;
                failed.append(failed.length() == 0 ? "" : "; ").append(s.optString("step")).append(": ").append(s.optString("detail", "no detail"));
                shown.append(' ').append(s.optString("text"));
            }
            LOGGER.warning("The new site " + safeDomain + " could not be isolated" + (failed.length() == 0 ? "" : " (" + failed + ")") + ": " + undone);
            return new JSONObject().put("success", false)
                    .put("message", I18n.tr("server.site.notCreatedNotIsolated", Map.of("error", isolation.optString("error") + shown)));
        }
        String isolationResult = I18n.tr("server.site.createdAs", Map.of("user", isolation.optString("user")));
        // Its logs rotated from tonight (SiteLogs).
        SiteLogs.ensureQuietly();

        // Cloudflare: automatic creation of the DNS record for the subdomain.
        String cfDnsMessage = maybeCreateCloudflareRecord(a.request(), safeDomain);
        j.appendLog("made");
        JSONObject responseJson = new JSONObject()
                .put("success", true)
                .put("message", I18n.tr("server.vhost.created") + " " + isolationResult)
                .put("site", safeDomain)
                .put("siteUser", isolation.optString("user", ""))
                .put("isolated", true);
        if (cfDnsMessage != null) responseJson.put("cfDnsMessage", cfDnsMessage);
        return responseJson;
    }

    /**
     * A creation that failed undone: its nginx file, if it was written, archived as a deleted site's is (nginx tested
     * again without it, the site's pool, user and states with it), and the site's folder, if this creation made it,
     * removed, never through a link. A file nginx's test would not let go stays, and so does the folder with the
     * certificate and key it names: without them nginx would not start. What was said.
     */
    public static String undoCreation(String domain, Path folder, boolean folderThere) {
        StringBuilder said = new StringBuilder();
        if (VirtualHost.exists(domain)) {
            VirtualHost.Reply removed = VirtualHost.delete(domain, false);
            said.append(removed.body().optBoolean("success") ? "its nginx file archived" : "its nginx file NOT archived: " + removed.body());
        }
        if (VirtualHost.exists(domain)) {
            said.append("; its folder kept: its nginx file is still in place");
        } else if (!folderThere) {
            try {
                removeTree(folder);
                said.append(said.length() > 0 ? "; " : "").append("its folder removed");
            } catch (IOException e) {
                LOGGER.warning("The new site " + domain + "'s folder NOT removed: " + e.getMessage());
                said.append(said.length() > 0 ? "; " : "").append("its folder NOT removed: ").append(e.getClass().getSimpleName());
            }
        }
        return said.length() == 0 ? "nothing to undo" : said.toString();
    }

    /** A tree removed without following a link (a link is removed, never what it points to). */
    static void removeTree(Path p) throws IOException {
        if (!Files.exists(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return;
        Files.walkFileTree(p, new java.nio.file.SimpleFileVisitor<>() {
            @Override public java.nio.file.FileVisitResult visitFile(Path f, java.nio.file.attribute.BasicFileAttributes a) throws IOException {
                Files.delete(f);
                return java.nio.file.FileVisitResult.CONTINUE;
            }
            @Override public java.nio.file.FileVisitResult postVisitDirectory(Path d, IOException e) throws IOException {
                if (e != null) throw e;
                Files.delete(d);
                return java.nio.file.FileVisitResult.CONTINUE;
            }
        });
    }

    /** How long the subdomain's records are waited for: the work part asks Cloudflare a few times, each within 35 seconds. */
    static final long SUBDOMAIN_SECONDS = 300;

    /**
     * If the request asks for the Cloudflare auto-DNS for a subdomain, its records made by the work part, which holds the
     * tokens (CloudflareDns, SITES-OUT-OF-ROOT.md stage 6b): every address record of the parent (cfSameIp) or a public
     * custom address. A message for the page, every value of the answer checked (SubdomainDns.message), or null if not
     * asked. Never throws: a DNS error does not make the site's making fail.
     */
    private static String maybeCreateCloudflareRecord(JSONObject req, String fqdn) {
        if (!req.optBoolean("cfAutoDns", false)) return null;
        int accountId = req.optInt("cfAccountId", 0);
        if (accountId <= 0) return null;
        if (fqdn.split("\\.").length < 3) return null; // not a subdomain
        try {
            JSONObject answer = CloudflareDns.ask(new JSONObject().put("op", "subdomain").put("name", fqdn)
                    .put("account", accountId).put("sameIp", req.optBoolean("cfSameIp", true))
                    .put("custom", req.optString("cfCustomContent", "")), SUBDOMAIN_SECONDS);
            return SubdomainDns.message(answer, fqdn);
        } catch (IOException e) {
            LOGGER.warning("Cloudflare record of " + fqdn + " not made: the work part did not answer (" + e.getMessage() + ")");
            return I18n.tr("server.vhost.cf.error", java.util.Map.of("error", I18n.tr("server.work.noAnswer")));
        } catch (RuntimeException e) {
            LOGGER.log(Level.WARNING, "Cloudflare record of " + fqdn + " not made", e);
            return I18n.tr("server.vhost.cf.error", java.util.Map.of("error", e.getClass().getSimpleName()));
        }
    }

    /**
     * Validate that a string is a valid PEM format.
     * @param pem The PEM string to validate
     * @param type The expected type (e.g., "CERTIFICATE", "PRIVATE KEY")
     * @return true if valid PEM format
     */
    public static boolean isValidPEM(String pem, String type) {
        if (pem == null || pem.trim().isEmpty()) {
            return false;
        }
        String beginMarker = "-----BEGIN ";
        String endMarker = "-----END ";

        // Check for BEGIN marker
        boolean hasBegin = pem.contains(beginMarker) && pem.contains("-----");
        boolean hasEnd = pem.contains(endMarker) && pem.contains("-----");

        // For certificates, allow multiple types
        if (type.equals("CERTIFICATE")) {
            return hasBegin && hasEnd &&
                   (pem.contains("BEGIN CERTIFICATE") || pem.contains("BEGIN TRUSTED CERTIFICATE"));
        }

        // For private keys, allow multiple formats
        if (type.equals("PRIVATE KEY")) {
            return hasBegin && hasEnd &&
                   (pem.contains("PRIVATE KEY") || pem.contains("RSA PRIVATE KEY") || pem.contains("EC PRIVATE KEY"));
        }

        return hasBegin && hasEnd;
    }
}
