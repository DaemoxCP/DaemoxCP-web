package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.security.PemTls;

import java.security.cert.CertPathValidator;
import java.security.cert.CertificateFactory;
import java.security.cert.PKIXParameters;
import java.security.cert.TrustAnchor;
import java.security.cert.X509Certificate;
import java.util.Date;
import java.util.HashSet;
import java.util.Set;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * A site's certificate checked before anything of it is written (VHOST-OVERHAUL.md stage 1, 01/12/2026): readable, valid
 * now, for the site's name and every alias, and the key really its own. Until then only the PEM's markers were looked
 * at, and a certificate for another name, expired or with another key reached nginx, which refused it after the files
 * were written (or served it). A self-signed certificate is allowed: browsers warn, the owner may want it.
 */
public final class SiteCertificateCheck {

    private SiteCertificateCheck() {}

    /** Null when the certificate fits the site; otherwise what is wrong, said for the page. */
    public static String problems(String domain, String aliases, String certificate, String key, String chain, Instant now) {
        // Readable, valid now, its key its own, the chain readable: PemTls, without a host (its wording is the panel's).
        PemTls.Check c = PemTls.check("", certificate, key, chain, now);
        List<String> errors = new ArrayList<>(c.errors());
        if (errors.isEmpty()) {
            try {
                X509Certificate leaf = PemTls.certificates(certificate).get(0);
                List<String> names = PemTls.names(leaf);
                if (!PemTls.covers(names, domain))
                    errors.add(I18n.tr("server.vhost.nameNotCovered", Map.of("name", domain, "names", String.join(", ", names))));
                if (aliases != null && !aliases.isBlank())
                    for (String a : aliases.trim().split("[,\\s]+"))
                        if (!a.isBlank() && !PemTls.covers(names, a))
                            errors.add(I18n.tr("server.vhost.aliasNotCovered", Map.of("alias", a, "names", String.join(", ", names))));
            } catch (Exception e) {
                errors.add(I18n.tr("console.tls.unreadable"));
            }
        }
        return errors.isEmpty() ? null : String.join(" ", errors);
    }

    /**
     * Null when the certificate chains, through the chain given, to a root the system trusts, now; otherwise why not.
     * For the certificates the panel gets itself (Let's Encrypt, VHOST-OVERHAUL.md stage 4): acme's output is a value
     * from outside, and a certificate it made up for root's key would be refused by every browser. A pasted one may stay
     * self-signed: the owner chose it.
     */
    public static String untrusted(String certificate, String chain, java.time.Instant now) {
        try {
            List<X509Certificate> path = new ArrayList<>(PemTls.certificates(certificate));
            if (path.isEmpty()) return I18n.tr("console.tls.unreadable");
            path = new ArrayList<>(path.subList(0, 1));
            if (chain != null && chain.contains("-----BEGIN")) path.addAll(PemTls.certificates(chain));
            Set<TrustAnchor> anchors = new HashSet<>();
            for (String block : SiteChain.roots())
                for (X509Certificate root : PemTls.certificates(block)) anchors.add(new TrustAnchor(root, null));
            if (anchors.isEmpty()) return "the system's roots not read (" + SiteChain.systemRoots + ")";
            // The path stops before a certificate that is itself a trusted root (Let's Encrypt's chains may end with one):
            // the trust store decides on it, as for any anchor, whose dates PKIX does not read. Kept in the path, a root
            // whose dates are past would refuse a certificate every browser takes (SiteHttpsTest 5b). A root still in its
            // dates validates either way (SiteAcmeTest, Pebble's root appended): that is why a fault planted here escaped
            // that test alone on 06/12/2026.
            List<X509Certificate> certs = new ArrayList<>();
            for (X509Certificate c : path) {
                boolean isAnchor = false;
                for (TrustAnchor a : anchors) if (a.getTrustedCert().equals(c)) { isAnchor = true; break; }
                if (isAnchor && !certs.isEmpty()) break;
                certs.add(c);
            }
            PKIXParameters params = new PKIXParameters(anchors);
            params.setRevocationEnabled(false);
            params.setDate(Date.from(now));
            CertPathValidator.getInstance("PKIX").validate(CertificateFactory.getInstance("X.509").generateCertPath(certs), params);
            return null;
        } catch (java.security.cert.CertPathValidatorException e) {
            return I18n.tr("server.acme.untrusted", Map.of("why", String.valueOf(e.getMessage())));
        } catch (Exception e) {
            return I18n.tr("server.acme.untrusted", Map.of("why", e.getClass().getSimpleName()));
        }
    }
}
