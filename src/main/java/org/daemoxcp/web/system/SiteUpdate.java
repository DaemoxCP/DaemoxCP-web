package org.daemoxcp.web.system;

import org.daemoxcp.web.handlers.vhost.SiteAudit;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.webserver.SSLWebServer;
import org.json.JSONObject;


/**
 * A site's form saved (/modify_virtualhost): its aliases and its certificate, checked and installed by root. The page
 * (UpdateVhost) runs in the work part and asks root (SiteOps, SITES-OUT-OF-ROOT.md stage 6c); the line is written here,
 * with the request's administrator and address.
 */
public final class SiteUpdate {

    private SiteUpdate() {}

    /** The form's values (the page's request as it came: only the fields read here count) checked and saved: the page's status and answer. */
    static VirtualHost.Reply update(JSONObject request, String who, String ip) throws java.io.IOException {

        String domain = request.optString("domain", "");
        String certificate = request.optString("certificate", "");
        String certificateKey = request.optString("certificateKey", "");
        String caCertificate = request.optString("caCertificate", "");
        String aliases = request.optString("aliases", ""); // New: get aliases

        // Only a virtual host that exists, with the exact name of its file: the name ends up in
        // file paths and inside the nginx configuration.
        if (!VirtualHost.exists(domain)) {
            return error(404, I18n.tr("server.vhost.notFound"), "");
        }
        // The key's field left empty: the site's own key, as it is (SITES-OUT-OF-ROOT.md stage 6a: the page no longer
        // carries it). Read here, never followed, and checked against the certificate as a pasted one is.
        boolean keyKept = certificateKey.isEmpty();
        if (keyKept) {
            certificateKey = SiteConfig.certificate(domain).keyText();
        }
        // Normalize PEM certificates to fix newline issues
        certificate = SSLWebServer.normalizePEM(certificate);
        certificateKey = SSLWebServer.normalizePEM(certificateKey);
        if (caCertificate != null && !caCertificate.isEmpty() && !caCertificate.equals("File not found")) {
            caCertificate = SSLWebServer.normalizePEM(caCertificate);
        }
        // The same checks as at creation: a broken certificate written to disk stops
        // nginx -t, and with it every other reload.
        if (!SiteMaking.isValidPEM(certificate, "CERTIFICATE")) {
            return error(400, I18n.tr("server.vhost.certInvalid"), domain);
        }
        if (!SiteMaking.isValidPEM(certificateKey, "PRIVATE KEY")) {
            return error(400, I18n.tr("server.vhost.keyInvalid"), domain);
        }
        if (caCertificate.contains("-----BEGIN") && !SiteMaking.isValidPEM(caCertificate, "CERTIFICATE")) {
            return error(400, I18n.tr("server.vhost.caInvalid"), domain);
        }

        // The aliases: each a host name, refused otherwise (VirtualHost.aliases, as at the making).
        VirtualHost.Aliases given = VirtualHost.aliases(domain, aliases);
        if (given.refused() != null) {
            return error(400, I18n.tr("server.vhost.aliasInvalid", java.util.Map.of("alias", given.refused())), domain);
        }
        String aliasNames = given.text();
        // The certificate for this site's name and aliases, valid now, its key its own (SiteCertificateCheck).
        String chainGiven = caCertificate.contains("-----BEGIN") ? caCertificate : "";
        java.time.Instant now = java.time.Instant.now();
        String certificateRead = SSLWebServer.normalizePEM(certificate), keyRead = SSLWebServer.normalizePEM(certificateKey);
        String certProblems = SiteCertificateCheck.problems(domain, aliasNames, certificateRead, keyRead, chainGiven, now);
        String before = SiteAcme.certificateInUse(domain);
        if (certProblems != null && SiteAcme.on(domain) && SiteAcme.sameCertificate(before, certificate)
                && SiteCertificateCheck.problems(domain, SiteConfig.settings(domain).aliases(), certificateRead, keyRead, chainGiven, now) == null) {
            // Let's Encrypt renews this site and its certificate does not cover a new alias (VHOST-OVERHAUL.md stage 5):
            // the certificate for the new names first, the aliases changed with its install; a failure leaves the site as
            // it was. Until then the form was refused, and the alias could not be added at all.
            JSONObject started = SiteCertificate.issue(domain, given.names(), who, ip);
            if (started.optBoolean("success")) started.put("message", I18n.tr("server.acme.forNewAliases"));
            return new VirtualHost.Reply(started.optBoolean("success") ? 200 : 409, started.put("domain", domain));
        }
        if (certProblems != null) {
            return error(400, I18n.tr("server.vhost.certNotFit", java.util.Map.of("why", certProblems)), domain);
        }

        // Written by the one writer of a site's certificate (SiteCertificateInstall: the files, the site's file drawn,
        // nginx -t, reloaded); refused, everything as it was, the certificate files and the file drawn from the settings
        // of before (until 01/12/2026 the new files stayed, broken). A pasted certificate is the site's own: the panel no
        // longer renews it from Let's Encrypt (SiteAcme); the form saved again with the certificate the site has (for its
        // aliases) pastes nothing, and the renewals go on.
        String aliasesBefore = SiteConfig.settings(domain).aliases();
        // A file that names a certificate of somebody's, and the form saved with that one: only the aliases change.
        boolean theirs = keyKept && !SiteConfig.certificate(domain).panels() && SiteAcme.sameCertificate(before, certificate);
        SiteConfig.Outcome names = theirs ? SiteConfig.write(domain, SiteConfig.settings(domain).withAliases(aliasNames), true) : null;
        SiteCertificateInstall.Outcome o = theirs ? new SiteCertificateInstall.Outcome(null, names.why()) : SiteCertificateInstall.install(
                domain, certificate, certificateKey, chainGiven, aliasNames);
        // Who changed what (SITES-OUT-OF-ROOT.md stage 6a): the aliases and the certificate before and after, the key
        // kept or new; never a key, never a certificate's text.
        org.daemoxcp.web.security.AuthStore.audit(who, "SITE_UPDATED", "site=" + domain + " aliases=" + SiteAudit.value(aliasesBefore.replace(' ', ','))
                + ">" + SiteAudit.value(aliasNames.replace(' ', ',')) + " certificate=" + SiteAudit.fingerprint(before) + ">"
                + SiteAudit.fingerprint(certificate) + " key=" + (keyKept ? "kept" : "new") + " success=" + o.ok(), ip);
        if (o.ok()) {
            if (!SiteAcme.sameCertificate(before, certificate)) SiteAcme.pasted(domain);
            return success(I18n.tr("server.vhost.updated"), domain);
        }
        return error(500, I18n.tr("server.vhost.changeRefused", java.util.Map.of("back", SSLWebServer.withoutPaths(SiteConfig.said(o.why())))), domain);
    }

    private static VirtualHost.Reply success(String message, String domain) {
        return new VirtualHost.Reply(200, new JSONObject().put("success", true).put("message", message).put("domain", domain));
    }

    /** A refusal in the pages' shape (PAGES-SHAPE.md): {"success": false, "error"}, with its status. */
    private static VirtualHost.Reply error(int statusCode, String message, String domain) {
        return new VirtualHost.Reply(statusCode, new JSONObject().put("success", false).put("error", message).put("domain", domain));
    }
}
