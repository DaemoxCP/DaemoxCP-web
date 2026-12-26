package org.daemoxcp.web.system;

import org.json.JSONArray;
import org.json.JSONObject;
import org.daemoxcp.web.cloudflare.CloudflareManager;
import org.daemoxcp.web.i18n.I18n;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The nginx virtual hosts: which ones exist, and how to delete one, and only that one.
 *
 * Deleting removes the site's nginx configuration: it moves it to an archive, it does not
 * erase it. Then it checks with nginx -t and reloads nginx; if nginx -t does not pass,
 * everything is put back as it was. The site folder stays as it is, with files, certificates
 * and logs; databases and backups stay too.
 *
 * On Cloudflare a setting of the single virtual host decides, "sync the deletion", on by
 * default. On: all the A, AAAA and CNAME records of the site's names are removed, with no
 * boxes to tick, except the ones something else depends on (see decide()). Off:
 * Cloudflare is not touched. Before, only the records ticked by hand were removed, and by
 * default only the ones that certainly led to this server were ticked.
 *
 * Before, deleting also erased the site folder. It was a GET with no session and no
 * CSRF, with the name taken from the query as it was: anyone who could reach the panel could
 * delete a site, and "vhostname=.." erased the whole of /home.
 */
public final class VirtualHost {

    private static final Logger LOGGER = Logger.getLogger(VirtualHost.class.getName());

    private VirtualHost() {}

    /** Where nginx reads virtual hosts from: "include .../vhosts/*.conf" in the http block. */
    public static final String VHOSTS = "/home/panel/configurations_files/vhosts";
    /** The same, from the panel's folder. */
    public static final String VHOSTS_IN_PANEL = "configurations_files/vhosts";
    /** Where the removed configurations go: outside the include, one folder per deletion. */
    public static final String ARCHIVE = "/home/panel/configurations_files/vhosts_deleted";
    /** The site folders: /home/panel/<name>. */
    public static final String SITES_ROOT = "/home/panel";

    // They are variables only so that the tests can work in a temporary folder, with a fake
    // nginx and network addresses of their own choosing.
    static Path vhosts = Path.of(VHOSTS);
    static Path archive = Path.of(ARCHIVE);
    static Path sites = Path.of(SITES_ROOT);
    static Nginx nginx = new RealNginx();

    /**
     * The key of the "sync the deletion with Cloudflare" setting, followed by the name
     * of the virtual host. Absent means on: it is the default.
     */
    public static final String SYNC_KEY = "vhost.cf_sync.";

    /** The HTTP code and the JSON body of a response. */
    public record Reply(int status, JSONObject body) {}

    /** How many of the site's records Cloudflare removed: the entries of a deletion's "dns" that say ok (none: 0). Pure. */
    public static int recordsRemoved(org.json.JSONArray dns) {
        int removed = 0;
        for (int i = 0; dns != null && i < dns.length(); i++) {
            JSONObject entry = dns.optJSONObject(i);
            if (entry != null && entry.optBoolean("ok")) removed++;
        }
        return removed;
    }

    /** The two nginx commands that are needed. */
    interface Nginx {
        Outcome probe();      // nginx -t
        Outcome reload();   // service nginx reload
    }

    record Outcome(boolean ok, String output) {}

    // ===================== Names =====================

    // The name of a virtual host as the panel creates it (SafeNames.site): letters, digits, dot and hyphen, and it
    // starts and ends with a letter or a digit. So never "." or "..", never a slash.

    // An exact DNS name, in lowercase: labels of 1 to 63 characters with no hyphen at the
    // edges, 253 characters at most.
    private static final Pattern DNS_NAME = Pattern.compile(
            "(?=.{1,253}$)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)*[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?");

    private static final Pattern SERVER_NAME = Pattern.compile("(?m)^[ \\t]*server_name\\s+([^;]*);");

    static boolean acceptableName(String name) {
        return org.daemoxcp.web.security.SafeNames.site(name);
    }

    /** The panel's own entries in its folder (/home/panel), where the sites' folders are too. */
    static final java.util.Set<String> PANEL_ENTRIES = java.util.Set.of("config", "configurations_files", "daemoxcp-web.jar", "database",
            "install_scripts", "sql_exports", "sql_imports", "websites_backups", "work", "work-config");

    /**
     * The names being made or deleted now (CreateVhost, DeleteVhost): one of the two at a time for a name. Without it a
     * making of a name could run inside its deletion (the deletion would take away the new site's user, pool and state)
     * or two makings could both find the name free (VHOST-OVERHAUL.md stage 5, review of 05/12/2026).
     */
    public static final java.util.Set<String> busy = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** A site's aliases as given in its forms: the names, or the one refused. */
    public record Aliases(List<String> names, String refused) {
        public String text() { return String.join(" ", names); }
    }

    /**
     * The aliases of a form (the making's and the site's), comma- or space-separated: one without a dot is a name under
     * the site's ("www" is www.<site>), each lowercase and once, never the site's own. One that is not a host name is
     * refused, never cleaned or dropped (VHOST-OVERHAUL.md stage 5; until then the making dropped it in silence). Pure.
     */
    public static Aliases aliases(String site, String text) {
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
        String own = site.toLowerCase(java.util.Locale.ROOT);
        for (String a : (text == null ? "" : text).trim().split("[,\\s]+")) {
            if (a.isEmpty()) continue;
            String full = (a.contains(".") ? a : a + "." + own).toLowerCase(java.util.Locale.ROOT);
            if (!org.daemoxcp.web.webserver.SecurityUtils.isValidDomain(full) || !org.daemoxcp.web.security.PemTls.dnsName(full))
                return new Aliases(List.of(), a.replaceAll("[^\\x20-\\x7E]", "?"));
            if (!full.equals(own)) out.add(full);
        }
        return new Aliases(new java.util.ArrayList<>(out), null);
    }

    /**
     * A name a new site may take: a full domain name (two labels at least, the last one letters as a top-level domain
     * is, or an IDN's xn--), never one of the panel's own entries in its folder. Found reading the code on 01/12/2026:
     * "config", "work" or "daemoxcp-web.jar" were accepted, and the site's folder would have been the panel's own, its
     * owner and rights changed by the site's making and isolation. Only for a new site: the sites there are keep being
     * managed by their names as they are. Pure.
     */
    public static boolean newSiteName(String name) {
        if (name == null || !acceptableName(name)) return false;
        String n = name.toLowerCase(java.util.Locale.ROOT);
        if (PANEL_ENTRIES.contains(n) || n.startsWith("daemoxcp-web.")) return false;
        return n.length() <= 253 && n.matches("([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.)+([a-z]{2,63}|xn--[a-z0-9-]{1,59})");
    }

    static boolean dnsName(String name) {
        return name != null && DNS_NAME.matcher(name).matches();
    }

    /**
     * The virtual hosts that exist: the <name>.conf files in the nginx folder. A folder that could not be read is no
     * site here: for the work that goes through every site (a renewal, a check) "none" is the safe reading. What tells
     * the administrator how many sites there are, or that there are no issues, reads {@link #inventoryRead}.
     */
    public static List<String> inventory() {
        List<String> names = inventoryRead();
        return names == null ? new ArrayList<>() : names;
    }

    /**
     * The same, or null when the folder could not be read (MAIL-PARITY.md stage 6, from DaemoxCP Mail's pull request
     * 354): a folder that is not there is no site (nginx not installed yet), one that is there but cannot be listed is
     * not "no sites". Until 18/12/2026 both were an empty list, and the home page said 0 sites, the Sites page "no
     * sites", the checks "no issues".
     */
    public static List<String> inventoryRead() {
        return inventoryRead(vhosts);
    }

    /** {@link #inventoryRead()} of another folder of virtual hosts (a panel's before the update: SitesBeforeUpdate). */
    public static List<String> inventoryRead(Path vhosts) {
        List<String> names = new ArrayList<>();
        if (Files.notExists(vhosts)) return names;
        if (!Files.isDirectory(vhosts)) {
            LOGGER.warning("Reading " + vhosts + " failed: not a folder");
            return null;
        }
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(vhosts)) {
            for (Path p : ds) {
                String f = p.getFileName().toString();
                // A link is not a virtual host of the panel's: whoever reads or rewrites the file would follow it.
                if (!f.endsWith(".conf") || f.contains(".backup") || !Files.isRegularFile(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)) continue;
                String name = f.substring(0, f.length() - 5);
                if (acceptableName(name)) names.add(name);
            }
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, "Reading " + vhosts + " failed", e);
            return null;
        }
        Collections.sort(names);
        return names;
    }

    /**
     * True if a virtual host with exactly this name exists. The caller then puts the name
     * in file paths and in the nginx configuration: here only what exists is accepted.
     */
    public static boolean exists(String name) {
        return acceptableName(name) && inventory().contains(name);
    }

    /** Where the sites' folders are (/home/panel): the tests move it, so that nothing of theirs lands among the real sites. */
    public static Path sitesRoot() {
        return sites;
    }

    /** Where the sites' nginx files are (VHOSTS): the tests move it, so that nothing of theirs lands among the real ones. */
    public static Path vhostsFolder() {
        return vhosts;
    }

    /** The folder of a site's certificate and key ({@code <sites>/<name>/ssl}): the tests move the sites' folder. */
    public static Path sslFolder(String name) {
        return sites.resolve(name).resolve("ssl");
    }

    /**
     * The exact names a configuration serves: the server_name ones in every block, in
     * lowercase. Left out are the ones that are not an exact DNS name: _, *.domain, .domain,
     * regular expressions.
     */
    static List<String> servedNames(String conf) {
        LinkedHashSet<String> names = new LinkedHashSet<>();
        Matcher m = SERVER_NAME.matcher(conf);
        while (m.find()) {
            for (String n : m.group(1).trim().split("\\s+")) {
                String x = n.toLowerCase(Locale.ROOT);
                if (dnsName(x)) names.add(x);
            }
        }
        return new ArrayList<>(names);
    }

    /** The names of a virtual host: its own and those in its server_name. */
    private static List<String> vhostNames(String vhost, String conf) {
        LinkedHashSet<String> names = new LinkedHashSet<>();
        String self = vhost.toLowerCase(Locale.ROOT);
        if (dnsName(self)) names.add(self);
        names.addAll(servedNames(conf));
        return new ArrayList<>(names);
    }

    /** Names served by the other virtual hosts: name -> the first virtual host serving it. */
    private static Map<String, String> othersNames(String vhost) throws IOException {
        Map<String, String> used = new HashMap<>();
        for (String other : inventory()) {
            if (other.equals(vhost)) continue;
            String conf;
            try {
                conf = Files.readString(vhosts.resolve(other + ".conf"), StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new IOException("cannot read the configuration of " + other, e);
            }
            for (String n : vhostNames(other, conf)) used.putIfAbsent(n, other);
        }
        return used;
    }

    // ===================== Cloudflare =====================

    /*
     * A site's records at Cloudflare are read, judged and removed by the work part (CloudflareDns, SITES-OUT-OF-ROOT.md
     * stage 6b): root holds no token. Root leaves out the names another site serves (it reads the sites' files), asks
     * for the plan, checks every value of it, and after the deletion asks for each record to go, which the work part
     * does only when Cloudflare still shows that very record under its id.
     */

    /** What the work part may say: the errors, a record's note, why a record stays, why one did not go. */
    static final Set<String> DNS_ERRORS = Set.of("server.vhost.dns.accountError", "server.vhost.dns.unknownZone",
            "server.vhost.dns.nameError", "server.vhost.dns.zoneUnreadable");
    static final Set<String> DNS_NOTES = Set.of("server.vhost.dns.aliasHere", "server.vhost.dns.aliasNotHere",
            "server.vhost.dns.aliasUnknown", "server.vhost.dns.unknownIfHere", "server.vhost.dns.pointsHere", "server.vhost.dns.pointsTo");
    static final Set<String> DNS_REASONS = Set.of("server.vhost.dns.cnameElsewhere", "server.vhost.dns.pointsElsewhere",
            "server.vhost.dns.uncheckedPointers", "server.vhost.dns.wouldBreak", "server.vhost.dns.mxPoints",
            "server.vhost.dns.cnameTarget", "server.vhost.dns.srvTarget", "server.vhost.dns.spfA");
    static final Set<String> DNS_NOT_REMOVED = Set.of("server.vhost.dns.accountGone", "server.vhost.dns.alreadyGone",
            "server.vhost.dns.changedSince");

    /**
     * How long root waits for the work part: the plan reads every account's zones and the names' records; a record's
     * removal is two of Cloudflare's requests, each ending within 35 seconds (CloudflareManager).
     */
    static final long PLAN_SECONDS = 300, REMOVE_SECONDS = 120;

    /** A record of the site's names as the work part proposed it, checked: what the page shows, what a deletion sends back. */
    private record Planned(JSONObject page, int account, String zoneId, String zoneName, String id, String type, String name,
                           String content, boolean proxied, int ttl, boolean remove) {}

    /** What is on Cloudflare for the names of a site, checked, as the page shows it. */
    private static final class Dns {
        int accounts;
        final List<Planned> records = new ArrayList<>();
        final JSONArray skipped = new JSONArray();
        final JSONArray others = new JSONArray();
        final JSONArray addresses = new JSONArray();
        final List<String> unmanaged = new ArrayList<>();
        final List<String> errors = new ArrayList<>();

        JSONObject json() {
            JSONArray rs = new JSONArray();
            for (Planned p : records) rs.put(new JSONObject(p.page().toString()));
            return new JSONObject().put("account", accounts).put("record", rs).put("skipped", skipped)
                    .put("others", others).put("unmanaged", new JSONArray(unmanaged))
                    .put("errors", new JSONArray(errors)).put("addresses", addresses);
        }
    }

    /**
     * The A, AAAA and CNAME records of the site's names, on every account, and for each the decision (the work part's
     * CloudflareDns.sitePlan). A name that another site still serves is not asked about at all.
     */
    private static Dns findDns(String vhost, List<String> names) {
        Dns d = new Dns();
        Map<String, String> others = null;
        try {
            others = othersNames(vhost);
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, "The other sites' names not read: no DNS record proposed", e);
        }
        List<String> asked = new ArrayList<>();
        if (others != null) for (String name : names) {
            String usedBy = others.get(name);
            if (usedBy == null) asked.add(name);
            else d.skipped.put(new JSONObject().put("name", name).put("reason", I18n.tr("server.vhost.dns.servedBy", Map.of("name", usedBy))));
        }
        JSONObject answer;
        try {
            answer = CloudflareDns.ask(new JSONObject().put("op", "site_plan").put("names", new JSONArray(asked)), PLAN_SECONDS);
        } catch (IOException e) {
            LOGGER.warning("The work part did not answer (site_plan): " + e.getMessage());
            d.errors.add(I18n.tr("server.work.noAnswer"));
            return d;
        }
        if (!readPlan(answer, asked, d)) {
            LOGGER.warning("The work part's answer is not one (site_plan)");
            Dns wrong = new Dns();
            wrong.errors.add(I18n.tr("server.work.badAnswer"));
            return wrong;
        }
        // Without knowing which names the other sites serve, removing a record could take one down: none proposed.
        if (others == null && d.accounts > 0)
            d.errors.add(I18n.tr("server.vhost.dns.noProposal", Map.of("error", I18n.tr("server.vhost.dns.othersUnread"))));
        return d;
    }

    /** The work part's plan read into d, each value checked; false when one is not right. */
    private static boolean readPlan(JSONObject a, List<String> asked, Dns d) {
        if (!(a.opt("accounts") instanceof Integer n) || n < 0) return false;
        d.accounts = n;
        JSONArray rs = a.optJSONArray("records"), others = a.optJSONArray("others"), unmanaged = a.optJSONArray("unmanaged");
        JSONArray errors = a.optJSONArray("errors"), addresses = a.optJSONArray("addresses");
        if (rs == null || others == null || unmanaged == null || errors == null || addresses == null
                || rs.length() > CloudflareDns.MAX_ITEMS || others.length() > asked.size() || unmanaged.length() > asked.size()
                || errors.length() > CloudflareDns.MAX_ITEMS || addresses.length() > CloudflareDns.MAX_ITEMS) return false;
        for (int i = 0; i < addresses.length(); i++) {
            InetAddress ad = TrustedProxy.address(addresses.optString(i));
            if (ad == null) return false;
            d.addresses.put(CloudflareDns.text(ad));
        }
        for (int i = 0; i < unmanaged.length(); i++) {
            String name = unmanaged.optString(i);
            if (!asked.contains(name)) return false;
            d.unmanaged.add(name);
        }
        for (int i = 0; i < others.length(); i++) {
            JSONObject o = others.optJSONObject(i);
            JSONArray types = o == null ? null : o.optJSONArray("types");
            if (types == null || !asked.contains(o.optString("name")) || types.isEmpty() || types.length() > 20) return false;
            JSONArray checked = new JSONArray();
            for (int k = 0; k < types.length(); k++) {
                String t = types.optString(k);
                if (!t.matches("[A-Z0-9]{1,10}")) return false;
                checked.put(t);
            }
            d.others.put(new JSONObject().put("name", o.optString("name")).put("types", checked));
        }
        for (int i = 0; i < errors.length(); i++) {
            org.daemoxcp.web.i18n.Translated t = CloudflareDns.said(errors.opt(i), DNS_ERRORS);
            if (t == null) return false;
            d.errors.add(t.here());
        }
        for (int i = 0; i < rs.length(); i++) {
            Planned p = planned(rs.optJSONObject(i), asked);
            if (p == null) return false;
            d.records.add(p);
        }
        return true;
    }

    /**
     * A record of the plan, checked: its account a number, its zone's and its own identifiers Cloudflare's, its name one
     * of the names asked about and in its zone, its content an address of its type or a host name, its note and its
     * reason things said with the keys expected; one that stays says why, one that goes says nothing. Null otherwise.
     */
    private static Planned planned(JSONObject r, List<String> asked) {
        if (r == null || !(r.opt("account") instanceof Integer account) || account < 1) return null;
        String zone = r.optString("zone"), id = r.optString("id"), type = r.optString("type"), content = r.optString("content");
        String zoneName = CloudflareDns.hostName(r.optString("zoneName")), name = CloudflareDns.hostName(r.optString("name"));
        if (!CloudflareManager.isCloudflareId(zone) || !CloudflareManager.isCloudflareId(id) || zoneName == null || name == null
                || !asked.contains(name) || !(name.equals(zoneName) || name.endsWith("." + zoneName))) return null;
        if (!CloudflareDns.addressContent(type, content) || !(r.opt("proxied") instanceof Boolean proxied) || !(r.opt("ttl") instanceof Integer ttl) || ttl < 1
                || !(r.opt("remove") instanceof Boolean remove)) return null;
        Object here = r.opt("pointsHere");
        if (here != JSONObject.NULL && !(here instanceof Boolean)) return null;
        org.daemoxcp.web.i18n.Translated note = CloudflareDns.said(r.opt("note"), DNS_NOTES);
        if (note == null) return null;
        org.daemoxcp.web.i18n.Translated reason = null;
        if (r.opt("reason") != JSONObject.NULL) {
            reason = CloudflareDns.said(r.opt("reason"), DNS_REASONS);
            if (reason == null) return null;
        }
        if (remove == (reason != null)) return null;
        JSONObject page = new JSONObject().put("id", id).put("type", type).put("name", name).put("content", content)
                .put("proxied", proxied).put("zone", zoneName).put("account", CloudflareDns.plain(r.optString("label")))
                .put("pointsHere", here).put("note", note.here()).put("remove", remove).put("reason", reason == null ? "" : reason.here());
        return new Planned(page, account, zone, zoneName, id, type, name, content, proxied, ttl, remove);
    }

    /**
     * A planned record removed by the work part, which removes it only when Cloudflare still shows it under its id:
     * the page's line with "ok" and what happened.
     */
    private static JSONObject removeRecord(Planned p) {
        JSONObject line = new JSONObject(p.page().toString());
        JSONObject asked = new JSONObject().put("account", p.account()).put("zone", p.zoneId()).put("id", p.id())
                .put("type", p.type()).put("name", p.name()).put("content", p.content());
        JSONObject answer;
        try {
            answer = CloudflareDns.ask(new JSONObject().put("op", "site_remove").put("records", new JSONArray().put(asked)), REMOVE_SECONDS);
        } catch (IOException e) {
            LOGGER.warning("The work part did not answer (site_remove): " + e.getMessage());
            return line.put("ok", false).put("message", I18n.tr("server.work.noAnswer"));
        }
        JSONArray results = answer.optJSONArray("results");
        JSONObject r = results == null || results.length() != 1 ? null : results.optJSONObject(0);
        if (r != null && Boolean.TRUE.equals(r.opt("ok"))) return line.put("ok", true).put("message", I18n.tr("server.vhost.dns.deleted"));
        if (r != null && Boolean.FALSE.equals(r.opt("ok"))) {
            Object why = r.opt("why");
            org.daemoxcp.web.i18n.Translated t = CloudflareDns.said(why, DNS_NOT_REMOVED);
            if (t == null) t = CloudflareDns.reason(why);
            if (t != null) return line.put("ok", false).put("message", t.here());
        }
        LOGGER.warning("The work part's answer is not one (site_remove)");
        return line.put("ok", false).put("message", I18n.tr("server.work.badAnswer"));
    }

    // ===================== Preview and deletion =====================

    /** A refusal in the pages' shape (PAGES-SHAPE.md): {"success": false, "error"}, with its status. */
    private static Reply error(int status, String message) {
        return new Reply(status, new JSONObject().put("success", false).put("error", message));
    }

    /** What would be removed and what stays. Changes nothing. */
    public static Reply deletionPreview(String vhost, boolean cloudflareSync) {
        if (!exists(vhost)) return error(404, I18n.tr("server.vhost.notFound"));
        Path conf = vhosts.resolve(vhost + ".conf");
        String text;
        try {
            text = Files.readString(conf, StandardCharsets.UTF_8);
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, "The nginx file of " + vhost + " not read", e);
            return error(500, I18n.tr("server.vhost.cantRead", Map.of("error", e.getClass().getSimpleName())));
        }
        List<String> names = vhostNames(vhost, text);
        Path folder = sites.resolve(vhost);
        return new Reply(200, new JSONObject()
                .put("success", true).put("vhost", vhost).put("conf", conf.toString())
                .put("archive", archive.toString()).put("folder", folder.toString())
                .put("folderExists", Files.isDirectory(folder))
                .put("siteUser", SiteUser.siteUserOf(vhost).map(SiteUser.User::name).orElse(""))
                .put("ftpUsers", new JSONArray(FtpServer.namesOf(vhost)))
                .put("names", new JSONArray(names))
                .put("cloudflareSync", cloudflareSync)
                // Sync off: Cloudflare is not even called.
                .put("dns", (cloudflareSync ? findDns(vhost, names) : new Dns()).json()));
    }

    /**
     * Deletes the virtual host and, if sync is on, its records on Cloudflare.
     * Which records is decided by the server now, by reading Cloudflare again: the page sends no
     * identifiers, so it cannot get a record removed that does not belong to the site.
     */
    public static Reply delete(String vhost, boolean cloudflareSync) {
        if (!exists(vhost)) return error(404, I18n.tr("server.vhost.notFound"));
        Path conf = vhosts.resolve(vhost + ".conf");
        String text;
        try {
            text = Files.readString(conf, StandardCharsets.UTF_8);
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, "The nginx file of " + vhost + " not read", e);
            return error(500, I18n.tr("server.vhost.cantRead", Map.of("error", e.getClass().getSimpleName())));
        }
        // Where its PHP runs, read from its file while it is still in nginx's folder: its crontab is there (the server's,
        // or its jail's), copied into the archive below (until 05/12/2026 it was read after the file had moved, and a
        // jailed site's crontab was never found).
        String placedAt = SitePhp.placement(vhost);

        // 1. The records to remove, decided now, before touching anything.
        List<Planned> toRemove = new ArrayList<>();
        JSONArray remaining = new JSONArray();
        if (cloudflareSync) {
            Dns d = findDns(vhost, vhostNames(vhost, text));
            if (!d.errors.isEmpty())
                return error(502, I18n.tr("server.vhost.cfFailed", Map.of("errors", String.join("; ", d.errors))));
            for (Planned p : d.records) {
                if (p.remove()) toRemove.add(p); else remaining.put(new JSONObject(p.page().toString()));
            }
        }

        // 2. The configuration leaves the nginx include: into the archive, with its backup
        //    copies (<name>.conf.backup.<ms>, written by the PHP and caching pages).
        Path folder;
        List<Path[]> moved = new ArrayList<>();
        try {
            folder = newArchiveFolder(vhost);
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, "The archive folder of " + vhost + " not made", e);
            return error(500, I18n.tr("server.vhost.cantArchive", Map.of("error", e.getClass().getSimpleName())));
        }
        try {
            List<Path> toMove = new ArrayList<>();
            toMove.add(conf);
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(vhosts)) {
                for (Path p : ds) if (p.getFileName().toString().startsWith(vhost + ".conf.backup.")) toMove.add(p);
            }
            for (Path p : toMove) {
                Path dest = folder.resolve(p.getFileName());
                move(p, dest);
                moved.add(new Path[] { p, dest });
            }
            // Its history (VhostHistory, since 01/12/2026) with it: a site made again by the same name starts its own.
            Path history = VhostHistory.folder(conf, vhost);
            if (Files.isDirectory(history, java.nio.file.LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(history)) {
                Path dest = folder.resolve("history");
                move(history, dest);
                moved.add(new Path[] { history, dest });
            }
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, "The nginx file of " + vhost + " not moved to the archive", e);
            String rest = putBack(moved, folder);
            return error(500, I18n.tr("server.vhost.cantMove", Map.of("error", e.getClass().getSimpleName()))
                    + " " + (rest.isEmpty() ? I18n.tr("server.branch.restored") : rest));
        }

        // 3. Without this file the configuration must still pass nginx -t; if not, it is put back.
        Outcome probe = nginx.probe();
        if (!probe.ok()) {
            String rest = putBack(moved, folder);
            Reply r = error(409, I18n.tr("server.vhost.nginxTestFails") + " "
                    + (rest.isEmpty() ? I18n.tr("server.vhost.nothingDeleted") : rest));
            LOGGER.warning("nginx -t refused the configuration without " + vhost + ": " + tail(probe.output()));
            r.body().put("output", shown(probe.output()));
            return r;
        }

        // 4. Reload. If it fails, the configuration stays removed and checked anyway: it applies
        //    from the next nginx start, and we say so.
        Outcome reload = nginx.reload();

        // 4b. The site's PHP-FPM pool leaves php-fpm.d, into the archive next to the configuration, with a copy of its
        //     crontab, read before its jail's user goes.
        String poolNote = SiteUser.removePool(vhost, folder);
        String crontabNote = SiteUser.saveCrontab(vhost, folder, placedAt);
        // Its FTP users, its folder out of the FTP jail and whoever is connected, while its user is still there (24/12/2026).
        String ftpNote = FtpServer.forget(vhost, line -> LOGGER.info("The FTP of " + vhost + ": " + line));
        // In a PHP jail: its pool, its folder's mount and its user there go too (PHP-JAILS.md stage 2).
        SitePhp.forget(vhost);
        // Its settings (SiteConfig) too: a site made again with the same name starts from its own.
        SiteConfig.forget(vhost);
        // Let's Encrypt's state, the order's key and request, acme.sh's folder of it (VHOST-OVERHAUL.md stage 4).
        SiteAcme.forget(vhost);
        // Its user, with its crontab, its limits, its pf and cron entries; the kept folder root's (VHOST-OVERHAUL.md stage 5).
        java.util.Optional<SiteUser.User> had = SiteUser.siteUserOf(vhost);
        String userNote = SiteUser.removeUser(vhost);
        String userRemoved = had.isPresent() && SiteUser.siteUserOf(vhost).isEmpty() ? had.get().name() : "";

        // 5. I record DNS.
        JSONArray outcomes = new JSONArray();
        JSONArray removed = new JSONArray();
        for (Planned p : toRemove) {
            JSONObject outcome = removeRecord(p);
            outcomes.put(outcome);
            if (outcome.getBoolean("ok")) removed.put(new JSONObject().put("zone", p.zoneName()).put("name", p.name())
                    .put("type", p.type()).put("content", p.content()).put("proxied", p.proxied()).put("ttl", p.ttl()));
        }
        // What is needed to put them back by hand: next to the archived configuration.
        String dnsNote = "";
        if (!removed.isEmpty()) {
            try {
                Files.writeString(folder.resolve("dns-deleted.json"), new JSONObject()
                        .put("vhost", vhost).put("deleted_utc", ZonedDateTime.now(ZoneOffset.UTC).toString())
                        .put("record", removed).toString(2) + "\n", StandardCharsets.UTF_8);
            } catch (IOException e) {
                LOGGER.log(Level.WARNING, "The list of " + vhost + "'s deleted records not written", e);
                dnsNote = I18n.tr("server.vhost.dns.listNotWritten", Map.of("error", e.getClass().getSimpleName()));
            }
        }

        LOGGER.info("Virtual host " + vhost + " deleted: configuration in " + folder
                + ", reload " + (reload.ok() ? "done" : "FAILED")
                + ", DNS records deleted " + removed.length() + " of " + toRemove.size());

        return new Reply(200, new JSONObject()
                .put("success", true).put("vhost", vhost)
                .put("archive", folder.toString())
                .put("folder", sites.resolve(vhost).toString())
                .put("reload", new JSONObject().put("ok", reload.ok())
                        .put("output", reload.ok() ? "" : shown(reload.output())))
                .put("cloudflareSync", cloudflareSync)
                .put("dns", outcomes).put("remaining", remaining).put("dnsNote", dnsNote).put("poolNote", poolNote)
                .put("userNote", String.join(" ", crontabNote, ftpNote, userNote).replaceAll(" {2,}", " ").strip()).put("userRemoved", userRemoved));
    }

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'");

    /** <archive>/<name>-<UTC date and time>: a new folder for every deletion. */
    private static Path newArchiveFolder(String vhost) throws IOException {
        Files.createDirectories(archive);
        String base = vhost + "-" + ZonedDateTime.now(ZoneOffset.UTC).format(STAMP);
        for (int i = 1; i <= 100; i++) {
            try {
                return Files.createDirectory(archive.resolve(i == 1 ? base : base + "-" + i));
            } catch (FileAlreadyExistsException e) {
                // Another one in the same second: try the next name.
            }
        }
        throw new IOException("too many deletions in the same second");
    }

    private static void move(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(from, to);
        }
    }

    /** Puts the files back in place. Returns "" if it succeeded, otherwise what is left to do. */
    private static String putBack(List<Path[]> moved, Path folder) {
        List<String> failed = new ArrayList<>();
        for (int i = moved.size() - 1; i >= 0; i--) {
            Path[] s = moved.get(i);
            try {
                move(s[1], s[0]);
            } catch (IOException e) {
                failed.add(s[1] + " -> " + s[0]);
            }
        }
        if (failed.isEmpty()) {
            try { Files.deleteIfExists(folder); } catch (IOException ignored) { /* it stays empty, harmless */ }
            return "";
        }
        LOGGER.severe("Virtual host configuration not put back: " + failed);
        return I18n.tr("server.vhost.restoreFailed", Map.of("count", failed.size()));
    }

    /**
     * nginx's words for the page: the last lines, without the paths in them (rule r19: until 06/12/2026 nginx's own
     * output went to the page whole, its configuration's paths with it); the log has them.
     */
    private static String shown(String output) {
        return org.daemoxcp.web.webserver.SSLWebServer.withoutPaths(tail(output));
    }

    /** The last lines of an output, so as not to send whole pages of log to the page. */
    private static String tail(String output) {
        if (output == null) return "";
        String s = output.strip();
        return s.length() <= 2000 ? s : "…" + s.substring(s.length() - 2000);
    }

    // ===================== nginx =====================

    private static final class RealNginx implements Nginx {
        @Override public Outcome probe() { return run("/usr/local/sbin/nginx", "-t"); }
        @Override public Outcome reload() {
            return outcome(NginxReload.run(java.time.Duration.ofSeconds(60), "reload"), "/usr/sbin/service", "nginx", "reload");
        }

        private static Outcome run(String... command) {
            // Shell reads the output while the command runs: a full buffer would stall it.
            return outcome(org.daemoxcp.web.util.Shell.run(java.time.Duration.ofSeconds(60), command), command);
        }

        private static Outcome outcome(org.daemoxcp.web.util.Shell.Result r, String... command) {
            if (r.timedOut()) return new Outcome(false, I18n.tr("server.vhost.cmdTimeout", Map.of("command", String.join(" ", command))));
            if (r.exitCode() == -3) return new Outcome(false, I18n.tr("server.vhost.cmdInterrupted", Map.of("command", String.join(" ", command))));
            if (r.exitCode() == -2) {
                LOGGER.warning(String.join(" ", command) + " not run: " + r.output());
                return new Outcome(false, String.join(" ", command) + ": IOException");
            }
            return new Outcome(r.exitCode() == 0, r.output());
        }
    }
}
