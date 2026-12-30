package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.util.FileText;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The sites' checker, root's side (SITES-OUT-OF-ROOT.md stage 6c): every site's file, certificate, key and chain checked
 * (a key said as there and readable or not, never the key), and the fixes (the file drawn again from its settings, the
 * keys root's only again), asked by the work part's /api/vhost_checker with the request's token (SiteOps "sites_check",
 * "sites_fix"), in the request's language. Until 05/12/2026 both ran in the page's handler, as root.
 */
public final class SiteChecker {
    private static final Logger LOGGER = Logger.getLogger(SiteChecker.class.getName());

    private SiteChecker() {}

    /**
     * Every site's issues: {"noFolder": true} without the sites' folder, otherwise {"success", "issues", "issues_count",
     * "needs_fix", "nginx_config_valid"}.
     */
    public static JSONObject scan() {
        // Where the sites are (VirtualHost.sitesRoot, which the tests move).
        String basePath = VirtualHost.sitesRoot().toString();
        // The sites' files where the list of sites is read (VirtualHost.vhostsFolder, which the tests move): until
        // 05/12/2026 a fixed path, so a test's sites were listed from its folder and read from the server's.
        Path vhostsPath = VirtualHost.vhostsFolder();
        if (!Files.isDirectory(vhostsPath, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return new JSONObject().put("noFolder", true);
        JSONArray issues = new JSONArray();
        // Only the virtual hosts whose names the panel gives (VirtualHost.inventory, SafeNames.site): the name goes into
        // paths and into nginx's configuration. A folder that could not be read fails the check (the page says the
        // panel's error): until 18/12/2026 it was "no issues".
        java.util.List<String> sites = VirtualHost.inventoryRead();
        if (sites == null) throw new IllegalStateException("the sites' folder could not be read");
        for (String domain : sites) {
            JSONArray domainIssues = checkVhost(domain, vhostsPath.resolve(domain + ".conf"), basePath);
            for (int i = 0; i < domainIssues.length(); i++) issues.put(domainIssues.getJSONObject(i));
        }
        return new JSONObject().put("success", true).put("issues", issues).put("issues_count", issues.length())
                .put("needs_fix", issues.length() > 0).put("nginx_config_valid", NginxControl.test.get() == null);
    }

    /**
     * Every site's issues fixed where a fix exists, nginx reloaded once at the end when a file was drawn again, the line
     * written with the request's administrator and address: {"success", "fixed", "fixed_count", "failed", "failed_count",
     * "nginx_reloaded"}. An unexpected error writes its line with success=false and is thrown.
     */
    public static JSONObject fix(String admin, String clientIp) {
        JSONArray fixed = new JSONArray();
        JSONArray failed = new JSONArray();
        java.util.Set<String> drawn = new java.util.TreeSet<>();
        try {
            // Where the sites are (VirtualHost.sitesRoot, which the tests move).
            String basePath = VirtualHost.sitesRoot().toString();
            Path vhostsPath = VirtualHost.vhostsFolder();

            // Every site's issues, the panel's sites only (VirtualHost.inventory, SafeNames.site): the name goes into paths and
            // into nginx's configuration.
            for (String domain : VirtualHost.inventory()) {
                Path confFile = vhostsPath.resolve(domain + ".conf");
                JSONArray domainIssues = checkVhost(domain, confFile, basePath);

                // Every fix of the file is the same: drawn again from its settings (SiteConfig), once per site, nginx
                // tested by the drawing and reloaded once at the end.
                Boolean redrawn = null;
                for (int i = 0; i < domainIssues.length(); i++) {
                    JSONObject issue = domainIssues.getJSONObject(i);
                    String type = issue.optString("type");
                    String action = REDRAWN.get(type);
                    if (action != null && "requires_manual".equals(issue.optString("fix"))) {
                        failed.put(issue);
                    } else if (action != null) {
                        if (redrawn == null) redrawn = redraw(domain);
                        if (redrawn) {
                            drawn.add(domain);
                            fixed.put(new JSONObject().put("domain", domain).put("issue", issue.optString("message")).put("action", I18n.tr(action)));
                        } else {
                            failed.put(issue);
                        }
                    } else if ("ssl_permission_error".equals(type)) {
                        if (fixSslPermissions(domain, basePath)) {
                            fixed.put(new JSONObject().put("domain", domain).put("issue", issue.optString("message")).put("action", I18n.tr("server.vhost.fix.perms")));
                        } else {
                            failed.put(issue);
                        }
                    } else if ("lines_not_kept".equals(type)) {
                        SiteConfig.notKeptSeen(domain);
                        fixed.put(new JSONObject().put("domain", domain).put("issue", issue.optString("message")).put("action", I18n.tr("server.vhost.fix.linesSeen")));
                    } else {
                        // Missing or corrupt certificate or key, a file not read: by hand.
                        failed.put(issue);
                    }
                }
            }

            boolean reloaded = !drawn.isEmpty() && NginxControl.reload.getAsBoolean();
            // A success when nothing is left (as SITES_KEYS_SECURED): until 05/12/2026 always one, issues left to fix by hand too.
            org.daemoxcp.web.security.AuthStore.audit(admin, "SITES_CHECKER_FIX", "fixed=" + fixed.length() + " failed=" + failed.length()
                    + " drawn=" + (drawn.isEmpty() ? "-" : String.join(",", drawn)) + " reloaded=" + reloaded + " success=" + failed.isEmpty(), clientIp);
            return new JSONObject().put("success", true).put("fixed", fixed).put("fixed_count", fixed.length()).put("failed", failed)
                    .put("failed_count", failed.length()).put("nginx_reloaded", reloaded);
        } catch (RuntimeException e) {
            org.daemoxcp.web.security.AuthStore.audit(admin, "SITES_CHECKER_FIX", "fixed=" + fixed.length() + " failed=" + failed.length()
                    + " drawn=" + (drawn.isEmpty() ? "-" : String.join(",", drawn)) + " success=false", clientIp);
            throw e;
        }
    }

    static JSONArray checkVhost(String domain, Path confFile, String basePath) {
        JSONArray issues = new JSONArray();

        try {
            String content = FileText.read(confFile);

            // 1. Check server_name for issues
            Pattern serverNamePattern = Pattern.compile("server_name\\s+([^;]+);");
            Matcher matcher = serverNamePattern.matcher(content);
            if (matcher.find()) {
                String serverNames = matcher.group(1).trim();
                String[] names = serverNames.split("\\s+");

                for (String name : names) {
                    // nginx's own way of saying "any name like this" and "no name", written by hand
                    if (name.startsWith("~") || name.equals("_") || name.equals("\"\"")) continue;
                    // Check for truncated aliases (e.g., "www." without domain)
                    if (name.endsWith(".") && !name.equals(domain + ".")) {
                        issues.put(new JSONObject()
                            .put("domain", domain)
                            .put("type", "truncated_alias")
                            .put("message", I18n.tr("server.vhost.check.truncatedAlias", java.util.Map.of("name", name)))
                            .put("fix", "remove_or_expand")
                            .put("value", name));
                    }

                    // Check for aliases without TLD
                    if (!name.contains(".") && !name.equals("localhost")) {
                        issues.put(new JSONObject()
                            .put("domain", domain)
                            .put("type", "invalid_alias")
                            .put("message", I18n.tr("server.vhost.check.aliasNoTld", java.util.Map.of("name", name)))
                            .put("fix", "expand_to_full_domain")
                            .put("value", name));
                    }

                    // Check for empty or whitespace-only names
                    if (name.trim().isEmpty()) {
                        issues.put(new JSONObject()
                            .put("domain", domain)
                            .put("type", "empty_alias")
                            .put("message", I18n.tr("server.vhost.check.emptyAlias"))
                            .put("fix", "remove"));
                    }
                }
            } else {
                issues.put(new JSONObject()
                    .put("domain", domain)
                    .put("type", "missing_server_name")
                    .put("message", I18n.tr("server.vhost.check.noServerName"))
                    .put("fix", "add_server_name"));
            }

            // 2. Check SSL certificate files
            SiteConfig.Certificate named = SiteConfig.certificate(domain, content, Paths.get(basePath, domain, "ssl"));
            Path certPath = named.file(), keyPath = named.key();

            // The ones its file names: a path only nginx knows (a variable) is not looked for. Never followed, never a FIFO, never more than a certificate (SmallFiles, security review of 01/12/2026, F68).
            if (certPath != null && !(named.panels() ? org.daemoxcp.web.util.SmallFiles.present(certPath) : Files.exists(certPath))) {
                issues.put(new JSONObject()
                    .put("domain", domain)
                    .put("type", "missing_certificate")
                    .put("message", I18n.tr("server.vhost.check.certMissing", java.util.Map.of("path", certPath.toString())))
                    .put("fix", "requires_manual"));
            } else if (certPath != null) {
                // Check if certificate is valid PEM
                String certContent = named.text();
                if (!certContent.contains("-----BEGIN CERTIFICATE-----")) {
                    issues.put(new JSONObject()
                        .put("domain", domain)
                        .put("type", "invalid_certificate")
                        .put("message", I18n.tr("server.vhost.check.certCorrupt"))
                        .put("fix", "requires_manual"));
                }
            }

            if (keyPath != null && !(named.panels() ? org.daemoxcp.web.util.SmallFiles.present(keyPath) : Files.exists(keyPath))) {
                issues.put(new JSONObject()
                    .put("domain", domain)
                    .put("type", "missing_key")
                    .put("message", I18n.tr("server.vhost.check.keyMissing", java.util.Map.of("path", keyPath.toString())))
                    .put("fix", "requires_manual"));
            } else if (keyPath != null) {
                // Check if key is valid PEM
                String keyContent = named.keyText();
                if (!keyContent.contains("-----BEGIN") || !keyContent.contains("PRIVATE KEY-----")) {
                    issues.put(new JSONObject()
                        .put("domain", domain)
                        .put("type", "invalid_key")
                        .put("message", I18n.tr("server.vhost.check.keyCorrupt"))
                        .put("fix", "requires_manual"));
                }
            }

            // 3. Check SSL paths in config match actual paths
            Matcher certMatcher = Pattern.compile("ssl_certificate\\s+([^;]+);").matcher(content);
            if (named.panels() && certMatcher.find()) {
                String configCertPath = certMatcher.group(1).trim();
                if (!Files.exists(NGINX.resolve(configCertPath.replaceAll("^[\"']|[\"']$", "")))) {
                    issues.put(new JSONObject()
                        .put("domain", domain)
                        .put("type", "cert_path_mismatch")
                        .put("message", I18n.tr("server.vhost.check.certPathMissing", java.util.Map.of("path", String.valueOf(configCertPath))))
                        .put("fix", "update_path"));
                }
            }

            // 4. The certificates nginx checks OCSP answers against (stapling, SiteChain; the CA bundle in a file of before):
            // a file missing or without a certificate stops nginx (Cloudflare's error 525). Drawn again, it is made anew
            // from the certificate, or the line goes.
            Matcher trusted = Pattern.compile("ssl_trusted_certificate\\s+([^;]+);").matcher(content);
            if (trusted.find()) {
                Path caPath = Paths.get(trusted.group(1).trim());
                if (!org.daemoxcp.web.util.SmallFiles.present(caPath)) {
                    issues.put(new JSONObject()
                        .put("domain", domain)
                        .put("type", "ca_bundle_missing")
                        .put("message", I18n.tr("server.vhost.check.caMissing"))
                        .put("fix", "draw_again"));
                } else {
                    String caContent = org.daemoxcp.web.util.SmallFiles.certificate(caPath);
                    if (!caContent.contains("-----BEGIN CERTIFICATE-----") ||
                        !caContent.contains("-----END CERTIFICATE-----")) {
                        issues.put(new JSONObject()
                            .put("domain", domain)
                            .put("type", "ca_bundle_invalid")
                            .put("message", I18n.tr("server.vhost.check.caCorrupt"))
                            .put("fix", "draw_again"));
                    }
                }
            }

            // 6. Lines of a hand-edited file the start did not keep (SiteConfig.ensureAtBoot): said until seen.
            String lost = SiteConfig.notKeptNote(domain);
            if (!lost.isEmpty()) {
                issues.put(new JSONObject()
                    .put("domain", domain)
                    .put("type", "lines_not_kept")
                    .put("message", I18n.tr("server.vhost.check.linesNotKept", java.util.Map.of("lines", lost.replace("\n", " | "))))
                    .put("fix", "seen"));
            }

            // 5. The certificate and the key root's only (SiteKeys): nginx's master reads them as root. Until 28/11/2026
            // this asked for the key to be readable by the group www, which let a link make nginx serve it.
            try {
                java.util.List<String> keyProblems = SiteKeys.problems(keyPath.getParent().getParent());
                if (!keyProblems.isEmpty()) {
                    issues.put(new JSONObject()
                        .put("domain", domain)
                        .put("type", "ssl_permission_error")
                        .put("message", I18n.tr("server.vhost.check.keyPerms", java.util.Map.of("problems", String.join("; ", keyProblems))))
                        .put("fix", "fix_permissions"));
                }
            } catch (Exception e2) {
                LOGGER.warning("Cannot check key permissions for " + domain + ": " + e2.getMessage());
            }

            // A file changed by hand is not drawn again by the "fix" of every site: its issues are said, and the site's page can
            // draw it whole when its administrator asks for that.
            if (SiteConfig.byHand(domain, content))
                for (int i = 0; i < issues.length(); i++) {
                    JSONObject issue = issues.getJSONObject(i);
                    if (REDRAWN.containsKey(issue.optString("type")))
                        issue.put("fix", "requires_manual").put("message", issue.optString("message") + " " + I18n.tr("server.vhost.check.byHand"));
                }

        } catch (Exception e) {
            // The kind of error on the page, its text in the log (rule r19).
            LOGGER.log(Level.WARNING, "Cannot check " + domain, e);
            issues.put(new JSONObject()
                .put("domain", domain)
                .put("type", "read_error")
                .put("message", I18n.tr("server.vhost.check.readError", java.util.Map.of("error", e.getClass().getSimpleName())))
                .put("fix", "check_permissions"));
        }

        return issues;
    }

    /** Where nginx looks for a path that does not begin with a slash. */
    private static final Path NGINX = Path.of("/usr/local/etc/nginx");

    /** The issues a drawing of the file fixes, with what is said for each. */
    private static final java.util.Map<String, String> REDRAWN = java.util.Map.of(
            "truncated_alias", "server.vhost.fix.serverName", "invalid_alias", "server.vhost.fix.serverName",
            "empty_alias", "server.vhost.fix.serverName", "missing_server_name", "server.vhost.fix.serverName",
            "cert_path_mismatch", "server.vhost.fix.sslPaths",
            "ca_bundle_missing", "server.vhost.fix.chainRedrawn", "ca_bundle_invalid", "server.vhost.fix.chainRedrawn");

    /** A fix is the site's file drawn again from its settings (SiteConfig): a drawn file has nothing left to fix. */
    private static boolean redraw(String domain) {
        try {
            SiteConfig.Outcome o = SiteConfig.write(domain, SiteConfig.settings(domain), false);
            if (!o.ok()) LOGGER.warning(domain + " not drawn again: " + o.why());
            return o.ok();
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, domain + " not drawn again", e);
            return false;
        }
    }

    /** The certificate and the key root's only again (SiteKeys); true if all is right after. */
    private static boolean fixSslPermissions(String domain, String basePath) {
        Path site = Paths.get(basePath, domain);
        if (!SiteKeys.secureQuietly(site)) return false;
        try {
            return SiteKeys.problems(site).isEmpty();
        } catch (IOException e) {
            return false;
        }
    }
}
