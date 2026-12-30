package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.util.FileText;
import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The SSL diagnosis of the sites, root's (SITES-OUT-OF-ROOT.md stage 6c): nginx's state and its error log, each site's
 * certificate, key, chain, nginx file and handshake. The page (SslDiagnosticsApi) runs in the work part, which has no
 * right to the sites' files nor to nginx's log, and asks root ("ssl_diagnostics", SiteOps), in the request's language.
 *
 * <p>Until 05/12/2026 the commands had no time bound (their output read before the wait), an error became JSON put
 * together by hand with its own text, nginx "not running" read as running, and an EC key was never its certificate's.
 * Now the answers are as in SiteApi, the commands bounded, the certificates read in Java (SITES-OUT-OF-ROOT.md 6a).
 */
public final class SslDiagnostics {
    private static final Logger LOGGER = Logger.getLogger(SslDiagnostics.class.getName());

    private SslDiagnostics() {}

    /** How nginx is asked whether it runs: its exit code says it (the tests give a command that answers either way). */
    static volatile String[] status = {"/usr/sbin/service", "nginx", "status"};

    /**
     * The diagnosis: nginx's state, the lines of its error log about TLS, and every site's (or the one named) certificate,
     * key, chain, nginx file and handshake. Root's: it reads the sites' files and nginx's log, which the work part cannot.
     */
    public static JSONObject report(String specificDomain) {
        JSONObject response = new JSONObject();
        response.put("success", true);
        response.put("timestamp", System.currentTimeMillis());

        try {
            // Where the sites are (VirtualHost.sitesRoot, which the tests move).
            String basePath = VirtualHost.sitesRoot().toString();

            // 1. System checks
            JSONObject system = new JSONObject();
            system.put("nginx_running", checkNginxRunning());
            system.put("nginx_config_valid", checkNginxConfig());
            // Which families listen: IPv4 alone refuses whoever comes over IPv6 (Cloudflare's 521).
            java.util.Set<String> families443 = Listening.families(443);
            system.put("port_443_listening", !families443.isEmpty());
            system.put("port_443_ipv4", families443.contains("4"));
            system.put("port_443_ipv6", families443.contains("6"));
            system.put("nginx_version", getNginxVersion());
            response.put("system", system);

            // 2. Get nginx error log (last 20 lines)
            response.put("nginx_errors", getNginxErrors());

            // 3. Domain-specific diagnostics
            JSONArray domains = new JSONArray();
            // The folder the sites' files are in (VirtualHost.vhostsFolder, which the tests move: until 05/12/2026 a fixed path).
            Path vhostsPath = VirtualHost.vhostsFolder();
            // Only the virtual hosts whose names the panel gives (VirtualHost.inventory, SafeNames.site): the name goes into
            // paths and into the commands. A folder that could not be read is an error, not "no site, all OK" (until
            // 18/12/2026).
            java.util.List<String> sites = VirtualHost.inventoryRead();
            if (sites == null) throw new java.io.IOException("the sites' folder could not be read");
            for (String domain : sites) {
                if (specificDomain != null && !domain.equals(specificDomain)) continue;
                domains.put(diagnoseDomain(domain, vhostsPath.resolve(domain + ".conf"), basePath));
            }

            response.put("domains", domains);

            // 4. Summary
            int totalDomains = domains.length();
            int domainsOk = 0;
            int domainsWithIssues = 0;
            for (int i = 0; i < domains.length(); i++) {
                JSONObject d = domains.getJSONObject(i);
                if (d.optBoolean("all_ok", false)) {
                    domainsOk++;
                } else {
                    domainsWithIssues++;
                }
            }

            JSONObject summary = new JSONObject();
            summary.put("total_domains", totalDomains);
            summary.put("domains_ok", domainsOk);
            summary.put("domains_with_issues", domainsWithIssues);
            summary.put("overall_status", domainsWithIssues == 0 &&
                response.getJSONObject("system").optBoolean("nginx_running") &&
                response.getJSONObject("system").optBoolean("nginx_config_valid") ? "OK" : "ISSUES");
            response.put("summary", summary);

        } catch (Exception e) {
            LOGGER.log(Level.SEVERE, "Error running diagnostics", e);
            response.put("success", false);
            response.put("error", I18n.tr("server.common.internalError"));
        }

        return response;
    }

    static JSONObject diagnoseDomain(String domain, Path confFile, String basePath) {
        JSONObject diag = new JSONObject();
        diag.put("domain", domain);
        JSONArray issues = new JSONArray();

        try {
            String vhostContent = FileText.read(confFile);
            String sslDir = basePath + "/" + domain + "/ssl/";
            // The certificate its file names: the panel's in ssl/, or one somebody wrote there.
            SiteConfig.Certificate named = SiteConfig.certificate(domain, vhostContent, Paths.get(sslDir));
            if (named.file() == null || named.key() == null) {
                // With a variable in its path only nginx knows it, at each visit: there is what nginx answers to look at.
                fileAndAnswer(diag, issues, domain, vhostContent, named);
                return diag;
            }
            Path certPath = named.reached(named.file()), keyPath = named.reached(named.key());
            Path caPath = Paths.get(sslDir + domain + ".ca-bundle.crt");

            // Check certificate file
            JSONObject certCheck = new JSONObject();
            certCheck.put("path", certPath.toString());
            // Never followed, never a FIFO, never more than a certificate (SmallFiles, security review of 01/12/2026, F68);
            // openssl only on what was read as a regular file.
            if (org.daemoxcp.web.util.SmallFiles.present(certPath)) {
                certCheck.put("exists", true);
                certCheck.put("size", org.daemoxcp.web.util.SmallFiles.size(certPath));

                String certContent = org.daemoxcp.web.util.SmallFiles.certificate(certPath);
                boolean validPem = certContent.contains("-----BEGIN CERTIFICATE-----") &&
                                   certContent.contains("-----END CERTIFICATE-----");
                certCheck.put("valid_pem", validPem);

                if (validPem) {
                    // Get certificate details using openssl
                    JSONObject certDetails = getCertificateDetails(certContent);
                    certCheck.put("details", certDetails);

                    if (certDetails.has("error")) {
                        issues.put(I18n.tr("server.diag.certReadError", java.util.Map.of("error", certDetails.getString("error"))));
                    }

                    // Check if certificate expired
                    if (certDetails.optBoolean("expired", false)) {
                        issues.put(I18n.tr("server.diag.certExpired"));
                    }

                    // CRITICAL: Check if certificate is valid for this domain
                    JSONObject domainCheck = checkCertificateDomain(certDetails, domain);
                    certCheck.put("domain_check", domainCheck);

                    if (!domainCheck.optBoolean("valid_for_domain", false)) {
                        String cn = domainCheck.optString("cn", "N/A");
                        JSONArray san = domainCheck.optJSONArray("san");
                        String sanStr = san != null ? san.toString() : I18n.tr("server.common.none");
                        issues.put(I18n.tr("server.diag.certWrongDomain", java.util.Map.of("cn", String.valueOf(cn), "san", String.valueOf(sanStr))));
                    }
                } else {
                    issues.put(I18n.tr("server.diag.certBadPem"));
                }
            } else {
                certCheck.put("exists", false);
                issues.put(I18n.tr("server.vhost.check.certMissing", java.util.Map.of("path", String.valueOf(certPath))));
            }
            diag.put("certificate", certCheck);

            // Check key file
            JSONObject keyCheck = new JSONObject();
            keyCheck.put("path", keyPath.toString());
            if (org.daemoxcp.web.util.SmallFiles.present(keyPath)) {
                keyCheck.put("exists", true);
                keyCheck.put("size", org.daemoxcp.web.util.SmallFiles.size(keyPath));

                String keyContent = org.daemoxcp.web.util.SmallFiles.certificate(keyPath);
                boolean validPem = (keyContent.contains("-----BEGIN PRIVATE KEY-----") ||
                                    keyContent.contains("-----BEGIN RSA PRIVATE KEY-----") ||
                                    keyContent.contains("-----BEGIN EC PRIVATE KEY-----")) &&
                                   keyContent.contains("-----END");
                keyCheck.put("valid_pem", validPem);

                if (!validPem) {
                    issues.put(I18n.tr("server.diag.keyBadPem"));
                }
            } else {
                keyCheck.put("exists", false);
                issues.put(I18n.tr("server.vhost.check.keyMissing", java.util.Map.of("path", String.valueOf(keyPath))));
            }
            diag.put("key", keyCheck);

            // Check if cert and key match
            if (org.daemoxcp.web.util.SmallFiles.regular(certPath) && org.daemoxcp.web.util.SmallFiles.regular(keyPath)) {
                boolean match = checkCertKeyMatch(certPath, keyPath);
                diag.put("cert_key_match", match);
                if (!match) {
                    issues.put(I18n.tr("server.diag.mismatch"));
                }
            }

            // Check CA bundle - IMPORTANT: validate it properly!
            JSONObject caCheck = new JSONObject();
            caCheck.put("path", caPath.toString());
            caCheck.put("exists", named.panels() && org.daemoxcp.web.util.SmallFiles.present(caPath));
            if (named.panels() && org.daemoxcp.web.util.SmallFiles.present(caPath)) {
                long caSize = org.daemoxcp.web.util.SmallFiles.size(caPath);
                caCheck.put("size", caSize);

                String caContent = org.daemoxcp.web.util.SmallFiles.certificate(caPath);
                boolean caValidPem = caContent.contains("-----BEGIN CERTIFICATE-----") &&
                                     caContent.contains("-----END CERTIFICATE-----");
                caCheck.put("valid_pem", caValidPem);

                if (!caValidPem) {
                    issues.put(I18n.tr("server.diag.caBadPem"));
                    caCheck.put("error", I18n.tr("server.diag.badPem"));
                } else {
                    // Verify with openssl
                    JSONObject caDetails = getCertificateDetails(caContent);
                    caCheck.put("details", caDetails);
                    if (caDetails.has("error")) {
                        issues.put(I18n.tr("server.diag.caUnreadable", java.util.Map.of("error", caDetails.optString("error"))));
                    }

                    // CRITICAL: Verify certificate chain - CA bundle must be valid for the certificate
                    if (org.daemoxcp.web.util.SmallFiles.regular(certPath)) {
                        JSONObject chainCheck = verifyCertificateChain(certPath.toString(), caPath.toString());
                        caCheck.put("chain_verification", chainCheck);

                        if (!chainCheck.optBoolean("chain_valid", false)) {
                            if (!chainCheck.optBoolean("self_signed", false)) {
                                issues.put(I18n.tr("server.diag.chainInvalid") + " " +
                                    chainCheck.optString("error", I18n.tr("server.diag.caNotForCert")));
                            }
                        } else {
                            caCheck.put("chain_status", I18n.tr("server.diag.chainOk"));
                        }

                        // Show certificate count in CA bundle
                        int certCount = chainCheck.optInt("ca_cert_count", 0);
                        caCheck.put("certificates_in_bundle", certCount);
                    }
                }

                // nginx sends the chain from <site>.fullchain.crt, made from the CA bundle (SiteChain, VHOST-OVERHAUL.md stage 3)
                if (vhostContent.contains(domain + ".fullchain.crt;") && !caValidPem) {
                    issues.put(I18n.tr("server.diag.trustedCorrupt"));
                }
            } else {
                // No CA bundle while nginx sends a chain made from one: a file drawn before the bundle went
                if (vhostContent.contains(domain + ".fullchain.crt;")) {
                    issues.put(I18n.tr("server.diag.chainWithoutCa"));
                }
            }
            diag.put("ca_bundle", caCheck);

            fileAndAnswer(diag, issues, domain, vhostContent, named);

        } catch (Exception e) {
            // The kind of error on the page, its text in the log (rule r19).
            LOGGER.log(Level.WARNING, "SSL diagnosis of " + domain + " not completed", e);
            diag.put("error", e.getClass().getSimpleName());
            issues.put(I18n.tr("server.diag.error", java.util.Map.of("error", e.getClass().getSimpleName())));
            diag.put("issues", issues);
            diag.put("all_ok", false);
        }

        return diag;
    }

    /** What the site's file names, and what nginx answers for the site. */
    private static void fileAndAnswer(JSONObject diag, JSONArray issues, String domain, String vhostContent, SiteConfig.Certificate named) {
        // Check vhost config
        JSONObject vhostCheck = new JSONObject();

        // Extract server_name
        Pattern snPattern = Pattern.compile("server_name\\s+([^;]+);");
        Matcher snMatcher = snPattern.matcher(vhostContent);
        if (snMatcher.find()) {
            vhostCheck.put("server_name", snMatcher.group(1).trim());
        }

        // Extract ssl_certificate path from config
        Pattern scPattern = Pattern.compile("ssl_certificate\\s+([^;]+);");
        Matcher scMatcher = scPattern.matcher(vhostContent);
        if (scMatcher.find()) {
            String configCertPath = scMatcher.group(1).trim();
            vhostCheck.put("ssl_certificate_path", configCertPath);
            Boolean pathExists = named.file() == null ? null : Files.exists(named.file());
            vhostCheck.putOpt("ssl_certificate_exists", pathExists);
            if (Boolean.FALSE.equals(pathExists)) {
                issues.put(I18n.tr("server.vhost.check.certPathMissing", java.util.Map.of("path", String.valueOf(configCertPath))));
            }
        }

        // Extract ssl_certificate_key path
        Pattern skPattern = Pattern.compile("ssl_certificate_key\\s+([^;]+);");
        Matcher skMatcher = skPattern.matcher(vhostContent);
        if (skMatcher.find()) {
            String configKeyPath = skMatcher.group(1).trim();
            vhostCheck.put("ssl_certificate_key_path", configKeyPath);
            Boolean pathExists = named.key() == null ? null : Files.exists(named.key());
            vhostCheck.putOpt("ssl_certificate_key_exists", pathExists);
            if (Boolean.FALSE.equals(pathExists)) {
                issues.put(I18n.tr("server.diag.keyPathMissing", java.util.Map.of("path", String.valueOf(configKeyPath))));
            }
        }

        diag.put("vhost_config", vhostCheck);

        // SSL handshake test
        JSONObject sslTest = testSSLHandshake(domain);
        diag.put("ssl_handshake", sslTest);
        if (!sslTest.optBoolean("success", false)) {
            issues.put(I18n.tr("server.diag.handshakeFailed", java.util.Map.of("error", sslTest.optString("error", I18n.tr("common.unknownError")))));
        }

        diag.put("issues", issues);
        diag.put("issues_count", issues.length());
        diag.put("all_ok", issues.length() == 0);
    }

    /** A command with a time bound, its output read while it runs (Shell.run): never left waiting. */
    private static org.daemoxcp.web.util.Shell.Result run(int seconds, String... cmd) {
        return org.daemoxcp.web.util.Shell.run(java.time.Duration.ofSeconds(seconds), cmd);
    }

    /** Whether nginx runs: service's own answer, its exit code (its text says "is not running" too). */
    private static boolean checkNginxRunning() {
        return run(10, status).success();
    }

    private static boolean checkNginxConfig() {
        return NginxControl.test.get() == null;
    }

    private static String getNginxVersion() {
        org.daemoxcp.web.util.Shell.Result r = run(10, "/usr/local/sbin/nginx", "-v");
        String first = r.outputTrim().lines().findFirst().orElse("");
        return r.success() && !first.isEmpty() ? first : "unknown";
    }

    private static JSONArray getNginxErrors() {
        JSONArray errors = new JSONArray();
        // Try common nginx error log locations
        String[] logPaths = {
            "/var/log/nginx/error.log",
            "/usr/local/var/log/nginx/error.log",
            "/var/log/nginx-error.log"
        };
        for (String logPath : logPaths) {
            if (!Files.isRegularFile(Paths.get(logPath), java.nio.file.LinkOption.NOFOLLOW_LINKS)) continue;
            // The last 30 lines
            org.daemoxcp.web.util.Shell.Result r = run(10, "/usr/bin/tail", "-30", logPath);
            if (!r.success()) {
                LOGGER.warning("nginx's error log not read: " + r);
                errors.put(I18n.tr("server.diag.logError", java.util.Map.of("error", r.timedOut() ? "timeout" : "exit " + r.exitCode())));
                break;
            }
            // Filter for SSL-related errors
            r.output().lines().filter(line -> line.contains("SSL") || line.contains("ssl") || line.contains("certificate")
                    || line.contains("handshake") || line.contains("error") || line.contains("failed")).forEach(errors::put);
            break;
        }
        return errors;
    }

    /**
     * The fields of the first certificate of a PEM text, read in Java (until 05/12/2026 three runs of openssl as root,
     * with no time bound): subject and issuer (RFC 2253), the dates in ISO 8601 UTC, the serial, the DNS names, whether
     * it has expired.
     */
    private static JSONObject getCertificateDetails(String pem) {
        JSONObject details = new JSONObject();
        try {
            java.security.cert.X509Certificate c = org.daemoxcp.web.security.PemTls.certificates(pem).get(0);
            details.put("subject", c.getSubjectX500Principal().getName());
            details.put("issuer", c.getIssuerX500Principal().getName());
            details.put("valid_from", c.getNotBefore().toInstant().toString());
            details.put("valid_until", c.getNotAfter().toInstant().toString());
            details.put("serial", c.getSerialNumber().toString(16).toUpperCase(java.util.Locale.ROOT));
            details.put("parse_success", true);
            java.util.List<String> names = org.daemoxcp.web.security.PemTls.names(c);
            if (!names.isEmpty()) {
                details.put("san", new JSONArray(names));
                details.put("san_raw", "DNS:" + String.join(", DNS:", names));
            }
            Matcher cnMatcher = Pattern.compile("CN\\s*=\\s*([^,/]+)").matcher(details.getString("subject"));
            if (cnMatcher.find()) details.put("cn", cnMatcher.group(1).trim());
            details.put("expired", java.time.Instant.now().isAfter(c.getNotAfter().toInstant()));
        } catch (Exception e) {
            LOGGER.log(Level.FINE, "Certificate not read", e);
            details.put("parse_success", false);
            details.put("error", e.getClass().getSimpleName());
        }
        return details;
    }

    /**
     * Check if certificate is valid for the specified domain.
     * Checks both CN (Common Name) and SAN (Subject Alternative Names).
     */
    private static JSONObject checkCertificateDomain(JSONObject certDetails, String domain) {
        JSONObject result = new JSONObject();
        result.put("domain", domain);
        result.put("valid_for_domain", false);

        try {
            // Check CN
            String cn = certDetails.optString("cn", "");
            boolean cnMatch = matchesDomain(cn, domain);
            result.put("cn", cn);
            result.put("cn_matches", cnMatch);

            // Check SAN
            JSONArray san = certDetails.optJSONArray("san");
            boolean sanMatch = false;
            if (san != null && san.length() > 0) {
                result.put("san", san);
                for (int i = 0; i < san.length(); i++) {
                    String sanEntry = san.getString(i);
                    if (matchesDomain(sanEntry, domain)) {
                        sanMatch = true;
                        break;
                    }
                }
            }
            result.put("san_matches", sanMatch);

            // Certificate is valid for domain if CN or SAN matches
            result.put("valid_for_domain", cnMatch || sanMatch);

            if (!cnMatch && !sanMatch) {
                result.put("error", I18n.tr("server.diag.certNotFor", java.util.Map.of("domain", domain, "cn", String.valueOf(cn), "san", san != null ? san.toString() : I18n.tr("server.diag.none"))));
            }

        } catch (Exception e) {
            result.put("error", I18n.tr("server.diag.domainCheckError", java.util.Map.of("error", e.getClass().getSimpleName())));
        }
        return result;
    }

    /**
     * Check if a certificate name (CN or SAN) matches the domain.
     * Supports wildcard certificates (*.example.com).
     */
    private static boolean matchesDomain(String certName, String domain) {
        if (certName == null || certName.isEmpty() || domain == null || domain.isEmpty()) {
            return false;
        }

        certName = certName.toLowerCase().trim();
        domain = domain.toLowerCase().trim();

        // Exact match
        if (certName.equals(domain)) {
            return true;
        }

        // Wildcard match (*.example.com matches sub.example.com but not example.com)
        if (certName.startsWith("*.")) {
            String wildcardBase = certName.substring(2); // Remove "*."
            // Domain must end with the wildcard base and have exactly one more level
            if (domain.endsWith("." + wildcardBase)) {
                String prefix = domain.substring(0, domain.length() - wildcardBase.length() - 1);
                // Prefix should not contain dots (only one subdomain level)
                return !prefix.contains(".");
            }
            // Also match the base domain itself for some CAs
            if (domain.equals(wildcardBase)) {
                return true;
            }
        }

        return false;
    }

    /**
     * Verify the certificate chain (certificate + CA bundle).
     * Returns detailed information about chain validity.
     */
    private static JSONObject verifyCertificateChain(String certPath, String caPath) {
        JSONObject result = new JSONObject();
        result.put("chain_valid", false);

        try {
            if (!org.daemoxcp.web.util.SmallFiles.regular(Paths.get(caPath)) || !org.daemoxcp.web.util.SmallFiles.regular(Paths.get(certPath))) {
                result.put("ca_exists", false);
                result.put("error", I18n.tr("server.diag.caFileMissing"));
                return result;
            }
            result.put("ca_exists", true);

            // Verify the certificate against the CA bundle, with a time bound
            org.daemoxcp.web.util.Shell.Result verify = run(20, "/usr/bin/openssl", "verify", "-CAfile", caPath, certPath);
            int exitCode = verify.timedOut() ? -1 : verify.exitCode();
            String outputStr = verify.outputTrim();
            result.put("verify_output", outputStr);
            result.put("chain_valid", exitCode == 0 && outputStr.contains(": OK"));

            if (exitCode != 0) {
                // Parse specific error
                if (outputStr.contains("unable to get local issuer certificate")) {
                    result.put("error", I18n.tr("server.diag.caIncomplete"));
                } else if (outputStr.contains("certificate signature failure")) {
                    result.put("error", I18n.tr("server.diag.badSignature"));
                } else if (outputStr.contains("self signed certificate")) {
                    result.put("error", I18n.tr("server.diag.selfSigned"));
                    result.put("self_signed", true);
                } else {
                    result.put("error", I18n.tr("server.diag.chainFailed", java.util.Map.of("output", outputStr)));
                }
            }

            // Count certificates in CA bundle
            String caContent = org.daemoxcp.web.util.SmallFiles.certificate(Paths.get(caPath));
            int certCount = 0;
            int idx = 0;
            while ((idx = caContent.indexOf("-----BEGIN CERTIFICATE-----", idx)) != -1) {
                certCount++;
                idx++;
            }
            result.put("ca_cert_count", certCount);

        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Chain not verified", e);
            result.put("error", I18n.tr("server.diag.chainError", java.util.Map.of("error", e.getClass().getSimpleName())));
        }
        return result;
    }

    /**
     * Whether the key is the certificate's own (PemTls.keyFits: a signature made with it verifies with the certificate).
     * Until 05/12/2026 the moduli of openssl x509 and openssl rsa were compared: an EC key, the kind acme.sh makes, was
     * never its certificate's.
     */
    private static boolean checkCertKeyMatch(Path certPath, Path keyPath) {
        try {
            java.security.cert.X509Certificate leaf = org.daemoxcp.web.security.PemTls.certificates(
                    org.daemoxcp.web.util.SmallFiles.certificate(certPath)).get(0);
            return org.daemoxcp.web.security.PemTls.keyFits(leaf, org.daemoxcp.web.util.SmallFiles.certificate(keyPath));
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Error checking cert/key match", e);
            return false;
        }
    }

    private static JSONObject testSSLHandshake(String domain) {
        JSONObject result = new JSONObject();
        // No input (EOF at once): s_client closes after the handshake; 10 seconds at most, its output read while it runs.
        org.daemoxcp.web.util.Shell.Result r = org.daemoxcp.web.util.Shell.runWithInput(java.time.Duration.ofSeconds(10), "",
                "/usr/bin/openssl", "s_client", "-connect", "127.0.0.1:443", "-servername", domain, "-brief");
        if (r.timedOut()) {
            result.put("success", false);
            result.put("error", I18n.tr("server.diag.timeout"));
            return result;
        }
        String outputStr = r.output() == null ? "" : r.output();
        result.put("output", outputStr);

        // Check for success indicators
        if (outputStr.contains("CONNECTION ESTABLISHED") ||
            outputStr.contains("Verification: OK") ||
            outputStr.contains("Verify return code: 0")) {
            result.put("success", true);
        } else if (outputStr.contains("handshake failure") ||
                   outputStr.contains("alert")) {
            result.put("success", false);
            result.put("error", I18n.tr("server.diag.handshakeFailedShort"));
        } else {
            // Assume success if no obvious error
            result.put("success", !outputStr.contains("error") && !outputStr.contains("failed"));
        }
        return result;
    }
}
