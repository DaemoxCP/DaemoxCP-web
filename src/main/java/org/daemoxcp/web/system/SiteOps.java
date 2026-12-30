package org.daemoxcp.web.system;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Set;

/**
 * The sites' settings, root's operations for the work part (SITES-OUT-OF-ROOT.md stage 6c): the pages of a site's
 * caching, response headers, PHP error profile and file drawn again run in the work part, which has no right to the
 * sites' files nor to the panel's database. Root reads a site's settings and draws its nginx file (SiteConfig: checked,
 * nginx -t, put back if refused, reloaded), and writes the audit line itself, with the administrator and the address
 * of the request (WorkOps' token): the work part cannot write one in someone else's name, nor skip it.
 *
 * <p>The route decides: each route reads only its own setting and changes only that, whatever the arguments say, and
 * every value is checked here again, as the page checked it (rule r4): a work part taken over can change no other
 * setting, no other site, nothing without an administrator's request in flight.
 */
final class SiteOps {

    private static final java.util.logging.Logger LOGGER = java.util.logging.Logger.getLogger(SiteOps.class.getName());

    private SiteOps() {}

    static final String CACHING = "/api/vhost_caching", HTTPS = "/api/vhost_https", PHP = "/vhost_php_api",
            REGENERATE = "/api/vhost_regenerate", LIST = "/get_vhosts", PARENT = "/vhost_parent_certs", SYNC = "/vhost_cf_sync",
            KEY = "/api/vhost_key", PERMISSIONS = "/api/fix_permissions", NGINX = "/api/nginx_health", KEYS = "/api/fix_all_ssl_permissions",
            CHECKER = "/api/vhost_checker", DIAG = "/api/ssl_diagnostics", USERS = "/api/vhost_users",
            CERT = "/api/vhost_certificate", MAKE = "/insert_vhost", UPDATE = "/modify_virtualhost", DELETE = "/delete_vhost",
            FILES = "/files_api";

    /** What the file manager only reads (site_files_read): the worker's operations by name, no other. */
    static final Set<String> FILES_READS = Set.of("list", "read", "stat", "find", "chunk", "versions", "read_version");

    /** The largest number of days a site's static files may be cached for (0: not cached). */
    static final int MAX_DAYS = 365;

    static void define() {
        // A site's setting, the route's own only: {"exists": false}, or {"exists": true, and the setting}.
        WorkOps.define(new WorkOps.Op("site_state", Set.of(CACHING, HTTPS, PHP), false, false, (ctx, a) -> {
            String domain = a.optString("domain", "");
            if (!VirtualHost.exists(domain)) return new JSONObject().put("exists", false);
            SiteConfig.Settings s = SiteConfig.settings(domain);
            JSONObject out = new JSONObject().put("exists", true);
            return switch (ctx.route) {
                case CACHING -> out.put("cachingDays", s.cachingDays()).put("own", new JSONArray(SiteConfig.own(domain, SiteConfig.Part.CACHING)));
                case HTTPS -> out.put("headers", s.headers().json()).put("own", new JSONArray(SiteConfig.own(domain, SiteConfig.Part.HEADERS)));
                default -> out.put("phpErrors", s.phpErrors()).put("own", new JSONArray(SiteConfig.own(domain, SiteConfig.Part.PHP_ERRORS)));
            };
        }));
        // The Sites list: each site's HSTS preload ({"sites": {name: true|false|null}}, null when its settings cannot be read).
        WorkOps.define(new WorkOps.Op("sites_preload", Set.of(HTTPS), false, false, (ctx, a) -> {
            JSONObject sites = new JSONObject();
            for (String site : VirtualHost.inventory()) {
                try {
                    sites.put(site, SiteConfig.settings(site).headers().hstsPreload());
                } catch (java.io.IOException e) {
                    sites.put(site, JSONObject.NULL);
                }
            }
            return new JSONObject().put("sites", sites);
        }));
        // The route's setting changed to {"value"} (none to draw the file again), the file drawn and the audit line
        // written: {"exists": false}, {"exists": true, "certsMissing": true}, or {"exists": true, "ok", "why" when not}.
        WorkOps.define(new WorkOps.Op("site_setting", Set.of(CACHING, HTTPS, PHP, REGENERATE), true, false, (ctx, a) -> {
            ctx.once("site_setting");
            String domain = a.optString("domain", "");
            if (!VirtualHost.exists(domain)) return new JSONObject().put("exists", false);
            SiteConfig.Settings before = SiteConfig.settings(domain), after;
            String what;
            switch (ctx.route) {
                case CACHING -> {
                    if (!(a.opt("value") instanceof Integer days) || days < 0 || days > MAX_DAYS) throw new WorkOps.Refused("not a number of days");
                    after = before.withCaching(days);
                    what = "name=caching_days before=" + before.cachingDays() + " after=" + days;
                }
                case HTTPS -> {
                    SiteConfig.Headers h = SiteConfig.Headers.strict(a.optJSONObject("value"));
                    if (h == null) throw new WorkOps.Refused("not the four switches");
                    after = before.withHeaders(h);
                    what = "name=https before=" + before.headers().switches() + " after=" + h.switches();
                }
                case PHP -> {
                    // One of the panel's profiles by its name (anything else, a number or an object included, is none).
                    String preset = a.optString("value", "");
                    if (!SiteConfig.PHP_ERRORS.containsKey(preset)) throw new WorkOps.Refused("not a profile");
                    after = before.withPhpErrors(preset);
                    what = "name=php_errors before=" + before.phpErrors() + " after=" + preset;
                }
                default -> {
                    // The file names the certificate and the key: they must be there, as files and not links.
                    Path ssl = VirtualHost.sslFolder(domain);
                    if (!Files.isRegularFile(ssl.resolve(domain + ".crt"), LinkOption.NOFOLLOW_LINKS)
                            || !Files.isRegularFile(ssl.resolve(domain + ".key"), LinkOption.NOFOLLOW_LINKS))
                        return new JSONObject().put("exists", true).put("certsMissing", true);
                    after = before;
                    what = "name=regenerate";
                }
            }
            // "Draw it again" writes the whole file, over what was changed by hand too: the page says so before asking.
            SiteConfig.Outcome o = switch (ctx.route) {
                case CACHING, HTTPS -> SiteConfig.write(domain, after, true);
                case PHP -> SiteConfig.writePhpErrors(domain, after, true);
                default -> SiteConfig.drawWhole(domain, true);
            };
            org.daemoxcp.web.security.AuthStore.audit(ctx.admin, "SITE_SETTING", "site=" + domain + " " + what + " success=" + o.ok(), ctx.clientIp);
            JSONObject out = new JSONObject().put("exists", true).put("ok", o.ok());
            return o.ok() ? out : out.put("why", o.why());
        }));

        // The Sites list: the names of the sites the panel has ({"sites": [...]}). A folder that could not be read is
        // refused, not an empty list (until 18/12/2026 the page said "no sites").
        WorkOps.define(new WorkOps.Op("sites_list", Set.of(LIST), false, false, (ctx, a) -> {
            java.util.List<String> sites = VirtualHost.inventoryRead();
            if (sites == null) throw new WorkOps.Refused("the sites' folder could not be read");
            return new JSONObject().put("sites", new JSONArray(sites));
        }));
        // The "New site" form: the most specific parent site with its certificate and key, its certificate and chain
        // (public) to fill the form; never its key, which the making copies on the server. {"found": false} or
        // {"found": true, "parentDomain", "certificate", "caCertificate"}.
        WorkOps.define(new WorkOps.Op("site_parent", Set.of(PARENT), false, false, (ctx, a) -> {
            String name = a.optString("name", "");
            if (!org.daemoxcp.web.webserver.SecurityUtils.isValidDomain(name)) throw new WorkOps.Refused("not a site's name");
            String[] labels = name.toLowerCase(java.util.Locale.ROOT).split("\\.");
            for (int i = 1; i + 1 < labels.length; i++) {
                String parent = String.join(".", java.util.Arrays.copyOfRange(labels, i, labels.length));
                // A site of the panel's: never the files a deleted site left behind.
                if (!VirtualHost.exists(parent) || SiteAcme.another(parent)) continue;
                Path ssl = VirtualHost.sslFolder(parent), crt = ssl.resolve(parent + ".crt"), key = ssl.resolve(parent + ".key"),
                        ca = ssl.resolve(parent + ".ca-bundle.crt");
                // Never followed, never a FIFO, never more than a certificate (SmallFiles, security review 01/12/2026, F68).
                String certificate = org.daemoxcp.web.util.SmallFiles.read(crt, org.daemoxcp.web.util.SmallFiles.CERTIFICATE);
                if (certificate != null && org.daemoxcp.web.util.SmallFiles.regular(key))
                    return new JSONObject().put("found", true).put("parentDomain", parent).put("certificate", certificate)
                            .put("caCertificate", org.daemoxcp.web.util.SmallFiles.certificate(ca));
            }
            return new JSONObject().put("found", false);
        }));
        // Whether deleting a site removes its Cloudflare records too: every site's switch ({"sync": {name: bool}}), and
        // one site's set ({"domain", "enabled"}), its line written here.
        WorkOps.define(new WorkOps.Op("sites_sync", Set.of(SYNC), false, false, (ctx, a) -> {
            JSONObject states = new JSONObject();
            for (String v : VirtualHost.inventory()) states.put(v, org.daemoxcp.web.webserver.SSLWebServer.syncCloudflare(v));
            return new JSONObject().put("sync", states);
        }));
        WorkOps.define(new WorkOps.Op("site_sync", Set.of(SYNC), true, false, (ctx, a) -> {
            ctx.once("site_sync");
            String domain = a.optString("domain", "");
            if (!VirtualHost.exists(domain)) return new JSONObject().put("exists", false);
            if (!(a.opt("enabled") instanceof Boolean enabled)) throw new WorkOps.Refused("not a switch");
            boolean before = org.daemoxcp.web.webserver.SSLWebServer.syncCloudflare(domain);
            boolean saved = org.daemoxcp.web.Main.dbManager.saveSetting(VirtualHost.SYNC_KEY + domain, enabled ? "1" : "0");
            org.daemoxcp.web.security.AuthStore.audit(ctx.admin, "SITE_SETTING", "site=" + domain + " name=cloudflare_sync before=" + before
                    + " after=" + enabled + " success=" + saved, ctx.clientIp);
            return new JSONObject().put("exists", true).put("saved", saved);
        }));
        // A site's private key, to the request that asked for it (its "vhostname", read from the request root checked
        // and confirmed), once: {"exists": false}, or {"exists": true, "key" when there is one}; its line written here.
        WorkOps.define(new WorkOps.Op("site_key", Set.of(KEY), false, false, (ctx, a) -> {
            String domain = a.optString("domain", "");
            if (!domain.equals(org.daemoxcp.web.webserver.ExchangeHelpers.param(ctx.query, "vhostname")))
                throw new WorkOps.Refused("not the site the request asked for");
            if (!ctx.keyGiven.compareAndSet(false, true)) throw new WorkOps.Refused("a key already given for this request");
            if (!VirtualHost.exists(domain)) return new JSONObject().put("exists", false);
            String key = SiteConfig.certificate(domain).keyText();
            boolean found = key.contains("PRIVATE KEY-----");
            org.daemoxcp.web.security.AuthStore.audit(ctx.admin, "SITE_KEY_SHOWN", "site=" + domain + " success=" + found, ctx.clientIp);
            JSONObject out = new JSONObject().put("exists", true);
            return found ? out.put("key", key) : out;
        }));
        // A site's files given their permissions back: an isolated site the isolation's (SiteUser), another one
        // u=rwX,go=rX walked without following links (SafeTree). {"exists": false}, {"exists": true, "noPublicHtml": true},
        // or {"exists": true, "isolated", "errors" or "files" and "folders", "ok"}; its line written here.
        WorkOps.define(new WorkOps.Op("site_permissions", Set.of(PERMISSIONS), true, false, (ctx, a) -> {
            ctx.once("site_permissions");
            String domain = a.optString("domain", "");
            if (!VirtualHost.exists(domain)) return new JSONObject().put("exists", false);
            // Its public_html a folder and not a link.
            if (!Files.isDirectory(VirtualHost.sitesRoot().resolve(domain).resolve("public_html"), LinkOption.NOFOLLOW_LINKS))
                return new JSONObject().put("exists", true).put("noPublicHtml", true);
            java.util.List<String> isolated;
            try {
                isolated = SiteUser.fixPermissionsIfIsolated(domain);
            } catch (RuntimeException e) {
                // Only an isolated site's work throws (its user gone from the system, say): its line says it was not done.
                org.daemoxcp.web.security.AuthStore.audit(ctx.admin, "SITE_PERMISSIONS", "site=" + domain + " isolated=true success=false", ctx.clientIp);
                throw e;
            }
            if (isolated != null) {
                org.daemoxcp.web.security.AuthStore.audit(ctx.admin, "SITE_PERMISSIONS", "site=" + domain + " isolated=true errors=" + isolated.size()
                        + " success=" + isolated.isEmpty(), ctx.clientIp);
                return new JSONObject().put("exists", true).put("isolated", true).put("errors", new JSONArray(isolated)).put("ok", isolated.isEmpty());
            }
            // Walked by name inside folders already open, never through a link and never by full path (SafeTree): the
            // site's PHP may swap a folder for a link while root works (F48), or hard-link a file of root's.
            SafeTree.Result r = SafeTree.tree(VirtualHost.sitesRoot(), java.util.List.of(domain, "public_html"), null, "u=rwX,go=rX");
            if (!r.otherNames().isEmpty())
                LOGGER.warning("Left as they are in " + domain + "/public_html, files with another name somewhere (a hard link): "
                        + r.otherNamesText());
            org.daemoxcp.web.security.AuthStore.audit(ctx.admin, "SITE_PERMISSIONS", "site=" + domain + " isolated=false"
                    + (r.ok() ? " files=" + r.files() + " folders=" + r.folders() : "") + " success=" + r.ok(), ctx.clientIp);
            if (!r.ok()) throw new java.io.IOException(r.errorText());
            return new JSONObject().put("exists", true).put("isolated", false).put("files", r.files()).put("folders", r.folders()).put("ok", true);
        }));
        // nginx's health: the diagnosis, and its repair with root's line (NginxHealth), in the request's language.
        WorkOps.define(new WorkOps.Op("nginx_state", Set.of(NGINX), false, false, (ctx, a) -> NginxHealth.diagnose()));
        WorkOps.define(new WorkOps.Op("nginx_repair", Set.of(NGINX), true, false, (ctx, a) -> {
            ctx.once("nginx_repair");
            return NginxHealth.repair(ctx.admin, ctx.clientIp);
        }));
        // Every site's certificate and key root's only again (SiteKeys), nginx reloaded when one was: {"noFolder": true}, or
        // {"fixed": [names], "failed": [names], "reloaded"}; root's line.
        WorkOps.define(new WorkOps.Op("sites_keys", Set.of(KEYS), true, false, (ctx, a) -> {
            ctx.once("sites_keys");
            if (!Files.isDirectory(VirtualHost.vhostsFolder(), LinkOption.NOFOLLOW_LINKS)) return new JSONObject().put("noFolder", true);
            JSONArray fixed = new JSONArray(), failed = new JSONArray();
            // Only the sites whose names the panel gives (VirtualHost.inventory, SafeNames.site): the name goes into paths.
            for (String domain : VirtualHost.inventory()) (secured(domain) ? fixed : failed).put(domain);
            boolean reloaded = fixed.length() > 0 && NginxControl.reload.getAsBoolean();
            org.daemoxcp.web.security.AuthStore.audit(ctx.admin, "SITES_KEYS_SECURED", "fixed=" + fixed.length() + " failed=" + failed.length()
                    + " reloaded=" + reloaded + " success=" + failed.isEmpty(), ctx.clientIp);
            return new JSONObject().put("fixed", fixed).put("failed", failed).put("reloaded", reloaded);
        }));
        // The sites' checker: what is wrong in each site's files ({"noFolder": true} or the scan), and the fix with root's
        // line (SiteChecker).
        WorkOps.define(new WorkOps.Op("sites_check", Set.of(CHECKER), false, false, (ctx, a) -> SiteChecker.scan()));
        WorkOps.define(new WorkOps.Op("sites_fix", Set.of(CHECKER), true, false, (ctx, a) -> {
            ctx.once("sites_fix");
            return SiteChecker.fix(ctx.admin, ctx.clientIp);
        }));
        // The SSL diagnosis, every site's or the one named ({"domain"}): {"exists": false}, or {"exists": true, "report"}
        // (SslDiagnostics).
        WorkOps.define(new WorkOps.Op("ssl_diagnostics", Set.of(DIAG), false, false, (ctx, a) -> {
            String domain = a.has("domain") ? a.optString("domain", "") : null;
            if (domain != null && !VirtualHost.exists(domain)) return new JSONObject().put("exists", false);
            return new JSONObject().put("exists", true).put("report", SslDiagnostics.report(domain));
        }));

        // The sites' users and PHP (SiteUser, SitePhpVersion): each site's user and how its PHP runs; one site's PHP
        // version; a site isolated, or every one not isolated yet, each with root's line; a site's PHP moved to another
        // version as a job of root's, and the job's state.
        WorkOps.define(new WorkOps.Op("sites_users", Set.of(USERS), false, false, (ctx, a) -> SiteUser.state()));
        WorkOps.define(new WorkOps.Op("site_php_state", Set.of(USERS), false, false, (ctx, a) -> {
            String domain = a.optString("domain", "");
            if (!VirtualHost.exists(domain)) return new JSONObject().put("exists", false);
            return new JSONObject().put("exists", true).put("state", SitePhpVersion.state(domain));
        }));
        WorkOps.define(new WorkOps.Op("site_isolate", Set.of(USERS), true, false, (ctx, a) -> {
            ctx.once("site_isolate");
            String domain = a.optString("domain", "");
            if (!VirtualHost.exists(domain)) return new JSONObject().put("exists", false);
            return new JSONObject().put("exists", true).put("result", isolated(domain, ctx));
        }));
        WorkOps.define(new WorkOps.Op("sites_isolate", Set.of(USERS), true, false, (ctx, a) -> {
            ctx.once("sites_isolate");
            JSONArray results = new JSONArray();
            int done = 0;
            JSONArray sites = SiteUser.state().getJSONArray("sites");
            for (int i = 0; i < sites.length(); i++) {
                JSONObject s = sites.getJSONObject(i);
                if (s.optBoolean("isolated")) continue;
                JSONObject e = isolated(s.getString("site"), ctx);
                if (e.optBoolean("success")) done++;
                results.put(e);
            }
            LOGGER.info("Isolation of every site by " + ctx.admin + ": " + done + "/" + results.length());
            // Each site's steps stay in the answer; the text says how many finished (the page shows the steps).
            return new JSONObject().put("success", done == results.length()).put("done", done).put("results", results)
                    .putOpt("error", done == results.length() ? null : org.daemoxcp.web.i18n.I18n.tr("server.site.partialAll",
                            java.util.Map.of("done", done, "total", results.length())));
        }));
        WorkOps.define(new WorkOps.Op("site_php", Set.of(USERS), true, false, (ctx, a) -> {
            ctx.once("site_php");
            String domain = a.optString("domain", "");
            if (!VirtualHost.exists(domain)) return new JSONObject().put("exists", false);
            return new JSONObject().put("exists", true).put("result", SitePhpVersion.start(domain, a.optString("choice", ""), ctx.admin, ctx.clientIp));
        }));
        WorkOps.define(new WorkOps.Op("site_php_status", Set.of(USERS), false, false, (ctx, a) -> SitePhpVersion.status(a.optString("job", ""))));
        // A site's certificate card (SiteCertificate): read by any request of the page; ordered, stopped, acme.sh's package
        // installed only for the request whose action root checked (the package needs system.manage and a recent
        // confirmation, more than an order), each with root's line.
        WorkOps.define(new WorkOps.Op("site_cert_job", Set.of(CERT), false, false, (ctx, a) -> {
            JSONObject j = SiteCertificate.job(a.optString("job", ""));
            return j == null ? new JSONObject() : new JSONObject().put("job", j);
        }));
        WorkOps.define(new WorkOps.Op("sites_certs", Set.of(CERT), false, false, (ctx, a) -> new JSONObject().put("sites", SiteCertificate.all())));
        WorkOps.define(new WorkOps.Op("site_cert_state", Set.of(CERT), false, false, (ctx, a) -> {
            String domain = a.optString("domain", "");
            if (!VirtualHost.exists(domain)) return new JSONObject().put("exists", false);
            return new JSONObject().put("exists", true).put("state", SiteCertificate.answer(domain));
        }));
        WorkOps.define(new WorkOps.Op("site_cert_issue", Set.of(CERT), true, false, (ctx, a) -> {
            ctx.once("site_cert_issue");
            String domain = a.optString("domain", "");
            if (!VirtualHost.exists(domain)) return new JSONObject().put("exists", false);
            return new JSONObject().put("exists", true).put("result", SiteCertificate.issue(domain, null, ctx.admin, ctx.clientIp));
        }, Set.of("issue")));
        WorkOps.define(new WorkOps.Op("site_cert_stop", Set.of(CERT), true, false, (ctx, a) -> {
            ctx.once("site_cert_stop");
            String domain = a.optString("domain", "");
            if (!VirtualHost.exists(domain)) return new JSONObject().put("exists", false);
            return new JSONObject().put("exists", true).put("result", SiteCertificate.stop(domain, ctx.admin, ctx.clientIp));
        }, Set.of("stop")));
        WorkOps.define(new WorkOps.Op("acme_install", Set.of(CERT), true, false, (ctx, a) -> {
            ctx.once("acme_install");
            return new JSONObject().put("result", SiteCertificate.installAcme(ctx.admin, ctx.clientIp));
        }, Set.of("install_acme")));
        // A site made, changed, deleted (SiteMaking, SiteUpdate, VirtualHost.delete): root checks what the page sent as
        // it came, runs it and writes its line; the page's status and answer as root made them ({"status", "body"}). One
        // of each per request; the making a job here, the page following it.
        WorkOps.define(new WorkOps.Op("site_make", Set.of(MAKE), true, false, (ctx, a) -> {
            ctx.once("site_make");
            return reply(SiteMaking.start(a, ctx.admin, ctx.clientIp));
        }));
        WorkOps.define(new WorkOps.Op("site_make_job", Set.of(MAKE), false, false, (ctx, a) -> {
            JSONObject j = SiteMaking.job(a.optString("job", ""));
            return j == null ? new JSONObject() : new JSONObject().put("job", j);
        }));
        WorkOps.define(new WorkOps.Op("site_form", Set.of(MAKE), false, false, (ctx, a) -> SiteMaking.form()));
        WorkOps.define(new WorkOps.Op("site_update", Set.of(UPDATE), true, false, (ctx, a) -> {
            ctx.once("site_update");
            return reply(SiteUpdate.update(a, ctx.admin, ctx.clientIp));
        }));
        WorkOps.define(new WorkOps.Op("site_delete_preview", Set.of(DELETE), false, false, (ctx, a) -> {
            String vhost = a.optString("vhost", "");
            return reply(VirtualHost.deletionPreview(vhost, org.daemoxcp.web.webserver.SSLWebServer.syncCloudflare(vhost)));
        }));
        WorkOps.define(new WorkOps.Op("site_delete", Set.of(DELETE), true, false, (ctx, a) -> {
            ctx.once("site_delete");
            return reply(deleted(a.optString("vhost", ""), ctx));
        }));
        // A site's files (SITES-OUT-OF-ROOT.md stage 6d): the file manager's page runs in the work part, root runs the
        // worker as the site's user (SiteFiles) and writes the lines. A folder listed or a file read for any request of
        // the page, a file's content shown with its line; each change only for the request whose action root read (the
        // action is the change: never one the arguments name), once.
        WorkOps.define(new WorkOps.Op("site_files_read", Set.of(FILES), false, false, (ctx, a) -> {
            String domain = a.optString("domain", "");
            if (!VirtualHost.exists(domain)) return new JSONObject().put("exists", false);
            String op = a.optString("op", ""), path = a.optString("path", "");
            // How a long change goes (FileJobs), for the administrator who asked it.
            if (op.equals("job")) return new JSONObject().put("exists", true).put("result", FileJobs.state(domain, ctx.admin, a.optString("job", "")));
            if (!FILES_READS.contains(op)) throw new WorkOps.Refused("not a reading of the files");
            JSONObject options = null;
            if (op.equals("chunk")) options = new JSONObject().put("offset", a.optLong("offset", 0)).put("version", a.optString("seen", ""));
            if (op.equals("read_version")) options = new JSONObject().put("time", a.optLong("time", 0));
            JSONObject asked = options;
            JSONObject r = FileJobs.quick(() -> SiteFiles.call(domain, op, path, op.equals("find") ? a.optString("name", "") : "", asked, null));
            // A file's content shown, or a file taken away: a line each. A large file is taken in pieces by one request,
            // with one line, the first piece's; a piece of another file by the same request has its own.
            boolean taken = op.equals("chunk"), again = taken && (domain + "/" + path).equals(ctx.fileTaken);
            if ((op.equals("read") || op.equals("read_version") || taken) && !again)
                org.daemoxcp.web.security.AuthStore.audit(ctx.admin, taken ? "SITE_FILE_DOWNLOADED" : "SITE_FILE_READ", "site=" + domain + " path="
                        + org.daemoxcp.web.handlers.vhost.SiteAudit.value(path) + (op.equals("read_version") ? " version=" + a.optLong("time", 0) : "")
                        + (taken ? " bytes=" + r.optLong("size", 0) : "") + " success=" + r.optBoolean("success"), ctx.clientIp);
            if (taken) ctx.fileTaken = domain + "/" + path;
            // The site's first folder: what the last night's check closed (SitePermissionCheck), said at its foot.
            if (op.equals("list") && path.isEmpty()) r.putOpt("nightly", SitePermissionCheck.of(domain));
            // A long change still going, started from here before the page was opened again: followed by the page.
            if (op.equals("list")) r.putOpt("job", FileJobs.going(domain, ctx.admin));
            return new JSONObject().put("exists", true).put("result", r);
        }));
        WorkOps.define(new WorkOps.Op("site_files_change", Set.of(FILES), true, false, (ctx, a) -> {
            ctx.once("site_files_change");
            String domain = a.optString("domain", "");
            if (!VirtualHost.exists(domain)) return new JSONObject().put("exists", false);
            return new JSONObject().put("exists", true).put("result", filesChanged(domain, ctx.action, a, ctx));
        }, org.daemoxcp.web.handlers.files.FilesApi.CHANGES));
    }

    /**
     * A change of a site's files ({@code action}: the request's, as root read it), run as the site's user, with its line:
     * the action, the path and the name the page sent (printable, at most 120 characters each), and the worker's code
     * when it refused. A file's content is never on the line.
     */
    private static JSONObject filesChanged(String domain, String action, JSONObject a, WorkOps.Context ctx) {
        String path = a.optString("path", ""), name = a.optString("name", "");
        byte[] content = null;
        boolean carries = action.equals("save") || action.equals("upload");
        if (carries) {
            try {
                content = java.util.Base64.getDecoder().decode(a.optString("content", ""));
            } catch (IllegalArgumentException e) {
                content = null;
            }
        }
        // Only the options of the action, by name: the worker checks what they are.
        JSONObject o = switch (action) {
            case "save" -> new JSONObject().put("version", a.optString("seen", "")).put("charset", a.optString("charset", ""));
            case "chmod" -> new JSONObject().put("mode", a.optString("mode", "")).put("inside", a.optBoolean("inside"))
                    .put("files", a.optString("files", "")).put("folders", a.optString("folders", ""));
            case "move", "copy", "extract" -> new JSONObject().put("to", a.optString("to", ""));
            case "upload" -> new JSONObject().put("id", a.optString("id", "")).put("offset", a.optLong("offset", -1)).put("total", a.optLong("total", -1))
                    .put("replace", a.optBoolean("replace"));
            case "upload_stop" -> new JSONObject().put("id", a.optString("id", ""));
            default -> null;
        };
        byte[] data = content;
        // One file deleted is a short change; only when it turns out to be a folder is it one that may take long.
        if (action.equals("delete")) {
            JSONObject one = FileJobs.inTurn(domain, () -> SiteFiles.call(domain, action, path, name, new JSONObject().put("single", true), null));
            if (!"isDir".equals(one.optString("code"))) return said(domain, action, a, ctx, null, null, one);
        }
        // A long one goes on by itself (FileJobs), and its line is written when it ends.
        if (SiteFiles.mayTakeLong(action, o)) return FileJobs.run(domain, ctx.admin, action,
                () -> said(domain, action, a, ctx, o, null, SiteFiles.call(domain, action, path, name, o, null)));
        JSONObject r;
        if (carries && content == null) r = SiteFilesWorker.refusal("failed");
        else if (content != null && content.length > (action.equals("save") ? SiteFilesWorker.MAX_WRITE : SiteFilesWorker.MAX_CHUNK)) r = SiteFilesWorker.refusal("tooLarge");
        else r = FileJobs.inTurn(domain, () -> SiteFiles.call(domain, action, path, name, o, data));
        return said(domain, action, a, ctx, o, content, r);
    }

    /** A change's line, and its outcome handed back. */
    private static JSONObject said(String domain, String action, JSONObject a, WorkOps.Context ctx, JSONObject o, byte[] content, JSONObject r) {
        String path = a.optString("path", ""), name = a.optString("name", "");
        boolean ok = r.optBoolean("success");
        // A file that arrives in pieces is one change: its line with the last piece, or with the one refused. Giving an
        // upload up changes nothing of the site's.
        if (ok && (action.equals("upload_stop") || (action.equals("upload") && !r.optBoolean("done")))) return r;
        StringBuilder what = new StringBuilder();
        if (action.equals("chmod")) {
            what.append(" mode=").append(org.daemoxcp.web.handlers.vhost.SiteAudit.value(a.optString("mode", "")));
            if (a.optBoolean("inside")) what.append(" inside=true files=").append(org.daemoxcp.web.handlers.vhost.SiteAudit.value(a.optString("files", "")))
                    .append(" folders=").append(org.daemoxcp.web.handlers.vhost.SiteAudit.value(a.optString("folders", "")));
            if (ok) what.append(" changed=").append(r.optInt("changed")).append(" left=").append(r.optInt("left"));
        }
        if (o != null && o.has("to")) what.append(" to=").append(org.daemoxcp.web.handlers.vhost.SiteAudit.value(a.optString("to", "")));
        if (action.equals("extract") && ok) what.append(" files=").append(r.optLong("files")).append(" folders=").append(r.optLong("folders"));
        if (action.equals("upload")) what.append(" bytes=").append(a.optLong("total", -1)).append(" replace=").append(a.optBoolean("replace"));
        org.daemoxcp.web.security.AuthStore.audit(ctx.admin, "SITE_FILES", "site=" + domain + " action=" + action + " path="
                + org.daemoxcp.web.handlers.vhost.SiteAudit.value(path) + (name.isEmpty() ? "" : " name=" + org.daemoxcp.web.handlers.vhost.SiteAudit.value(name))
                + what + (action.equals("save") && content != null ? " bytes=" + content.length : "") + " success=" + ok
                + (ok ? "" : " code=" + org.daemoxcp.web.handlers.vhost.SiteAudit.value(r.optString("code", "failed"))), ctx.clientIp);
        return r;
    }

    /** A page's status and answer as root made them. */
    private static JSONObject reply(VirtualHost.Reply r) {
        return new JSONObject().put("status", r.status()).put("body", r.body());
    }

    /**
     * A site deleted (VirtualHost.delete), one deletion or making of a name at a time (VirtualHost.busy), with root's
     * line: its user removed, the records Cloudflare removed, the folder kept; a name the panel does not have is no
     * deletion. Once deleted its logs are no longer rotated and its "sync with Cloudflare" setting is gone, so a site made
     * again with the name starts from the default.
     */
    private static VirtualHost.Reply deleted(String vhost, WorkOps.Context ctx) throws Exception {
        String busyName = vhost.toLowerCase(java.util.Locale.ROOT);
        if (!VirtualHost.busy.add(busyName)) {
            return new VirtualHost.Reply(409, new JSONObject().put("success", false).put("error",
                    org.daemoxcp.web.i18n.I18n.tr("server.vhost.busy")));
        }
        try {
            // Its files being copied, opened, deleted or backed up (FileJobs): the deletion takes its user away under them.
            if (!FileJobs.idle(vhost)) {
                return new VirtualHost.Reply(409, new JSONObject().put("success", false).put("error",
                        org.daemoxcp.web.i18n.I18n.tr("server.vhost.filesBusy")));
            }
            VirtualHost.Reply r = VirtualHost.delete(vhost, org.daemoxcp.web.webserver.SSLWebServer.syncCloudflare(vhost));
            if (r.status() != 404) {
                org.daemoxcp.web.security.AuthStore.audit(ctx.admin, "SITE_DELETED", "site=" + vhost + " user="
                        + org.daemoxcp.web.handlers.vhost.SiteAudit.value(r.body().optString("userRemoved")) + " records_removed="
                        + VirtualHost.recordsRemoved(r.body().optJSONArray("dns")) + " folder=kept success="
                        + r.body().optBoolean("success", false), ctx.clientIp);
            }
            if (r.body().optBoolean("success", false)) {
                SiteLogs.ensureQuietly();
                org.daemoxcp.web.Main.dbManager.deleteSetting(VirtualHost.SYNC_KEY + vhost);
                // The MySQL accounts it used: no site, their certificates made again, the ones it had revoked.
                MysqlAccounts.siteGone(vhost);
            }
            return r;
        } finally {
            VirtualHost.busy.remove(busyName);
        }
    }

    /**
     * A site isolated (SiteUser.isolate), root's line with the request's administrator and address. Not while its files are
     * worked on (FileJobs): what a copy made by root was still to bring in would stay root's, for the site to never change.
     */
    private static JSONObject isolated(String domain, WorkOps.Context ctx) {
        String busyName = domain.toLowerCase(java.util.Locale.ROOT);
        JSONObject r;
        if (!VirtualHost.busy.add(busyName)) {
            r = new JSONObject().put("success", false).put("error", org.daemoxcp.web.i18n.I18n.tr("server.vhost.busy"));
        } else {
            try {
                r = FileJobs.idle(domain) ? SiteUser.isolate(domain)
                        : new JSONObject().put("success", false).put("error", org.daemoxcp.web.i18n.I18n.tr("server.w.fm.busy"));
            } finally {
                VirtualHost.busy.remove(busyName);
            }
        }
        LOGGER.info("Isolation of " + domain + " by " + ctx.admin + ": " + (r.optBoolean("success") ? "done as " + r.optString("user") : r.optString("error")));
        org.daemoxcp.web.security.AuthStore.audit(ctx.admin, "SITE_ISOLATED", "vhost=" + domain + " user=" + r.optString("user")
                + " success=" + r.optBoolean("success"), ctx.clientIp);
        return r;
    }

    /** A site's certificate and key root's only again (SiteKeys); true if all is right after. */
    private static boolean secured(String domain) {
        Path site = VirtualHost.sitesRoot().resolve(domain);
        if (!SiteKeys.secureQuietly(site)) return false;
        try {
            return SiteKeys.problems(site).isEmpty();
        } catch (java.io.IOException e) {
            LOGGER.log(java.util.logging.Level.WARNING, "Key permissions of " + domain + " not checked", e);
            return false;
        }
    }
}
