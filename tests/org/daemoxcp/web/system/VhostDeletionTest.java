package org.daemoxcp.web.system;

import org.json.JSONArray;
import org.json.JSONObject;
import org.daemoxcp.web.cloudflare.CloudflareManager;
import org.daemoxcp.web.cloudflare.CloudflareManager.DnsRecord;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.db.DatabaseManager.CloudflareAccount;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Deleting a virtual host removes only the virtual host, and on Cloudflare what it must.
 *
 * Before, /delete_vhost also deleted the site's folder (files, certificates, logs), with a
 * GET without session or CSRF and with the name taken from the query as it was: "vhostname=.."
 * deleted /home. On Cloudflare it removed nothing. Here, in a temporary folder, with a
 * fake nginx and a fake Cloudflare:
 *  - the site's folder stays intact, the configuration goes to the archive with its copies;
 *  - if nginx -t does not pass, everything is put back as it was, and Cloudflare is not touched;
 *  - with sync on, all the A, AAAA and CNAME records of the site are removed, without
 *    checkboxes: the zone apex too, if nothing depends on it. What stays: the records that
 *    point to another server, the names served by another virtual host, and those something
 *    depends on (target of an MX, a CNAME or an SRV, a name authorized by an SPF with "a");
 *  - with sync off, Cloudflare is not even called;
 *  - odd names (.., slashes) never reach the disk.
 *
 * The server's messages come out in English: the expected texts are read by key from
 * lang/en.json.
 */
public class VhostDeletionTest {

    private static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK   " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static String id(int n) { return String.format("%032x", n); }

    /**
     * True if the message contains the English text of the key, whatever its {values} are:
     * for a message whose values are long or not worth rebuilding.
     */
    static boolean fits(String message, String key) {
        String regex = Arrays.stream(I18n.tr(key).split("\\{[A-Za-z0-9_]+\\}", -1))
                .map(Pattern::quote).collect(Collectors.joining(".*"));
        return Pattern.compile(regex, Pattern.DOTALL).matcher(message).find();
    }

    // ---------- fake Cloudflare ----------
    static final class FakeCloudflare extends CloudflareManager {
        final Map<String, List<Zone>> zone = new HashMap<>();          // token -> zone
        final Map<String, List<DnsRecord>> record = new HashMap<>();   // zoneId -> record
        final List<String> deleted = new ArrayList<>();
        final Set<String> zonesInError = new LinkedHashSet<>();        // tokens that make listZones fail
        final Set<String> namesInError = new LinkedHashSet<>();        // names that make listRecords fail
        final Set<String> wholeZonesInError = new LinkedHashSet<>();  // zones that make listAllRecords fail
        int calls = 0, zoneCalls = 0;
        /** Why every deletion is refused, when set. */
        Reason deleteRefusal;

        @Override public ZoneList listZones(String token) {
            calls++;
            zoneCalls++;
            if (zonesInError.contains(token)) return new ZoneList(false, List.of(), Reason.words("Authentication error"));
            return new ZoneList(true, zone.getOrDefault(token, List.of()), null);
        }
        @Override public RecordList listRecords(String token, String zoneId, String name) {
            calls++;
            if (namesInError.contains(name)) return new RecordList(false, List.of(), Reason.words("timeout"));
            List<DnsRecord> out = new ArrayList<>();
            for (DnsRecord r : record.getOrDefault(zoneId, List.of())) if (r.name.equalsIgnoreCase(name)) out.add(r);
            return new RecordList(true, out, null);
        }
        @Override public RecordList listAllRecords(String token, String zoneId) {
            calls++;
            if (wholeZonesInError.contains(zoneId)) return new RecordList(false, List.of(), Reason.words("rate limited"));
            return new RecordList(true, new ArrayList<>(record.getOrDefault(zoneId, List.of())), null);
        }
        @Override public RecordOp deleteRecord(String token, String zoneId, String recordId) {
            calls++;
            if (deleteRefusal != null) return new RecordOp(false, null, deleteRefusal);
            deleted.add(recordId);
            record.getOrDefault(zoneId, new ArrayList<>()).removeIf(r -> r.id.equals(recordId));
            return new RecordOp(true, recordId, Reason.words("Record deleted"));
        }
    }

    // ---------- fake nginx ----------
    static final class FakeNginx implements VirtualHost.Nginx {
        boolean testOk = true, reloadOk = true;
        int probes = 0, reloads = 0;
        Path vhostsSeen;                 // to check that nginx -t runs WITHOUT the file
        boolean confPresentAtTest;
        String vhostToWatch;
        @Override public VirtualHost.Outcome probe() {
            probes++;
            if (vhostToWatch != null) confPresentAtTest = Files.exists(vhostsSeen.resolve(vhostToWatch + ".conf"));
            return new VirtualHost.Outcome(testOk, testOk ? "syntax is ok" : "nginx: [emerg] unknown \"upstream_x\" variable\nnginx: configuration file /usr/local/etc/nginx/nginx.conf test failed");
        }
        @Override public VirtualHost.Outcome reload() {
            reloads++;
            return new VirtualHost.Outcome(reloadOk, reloadOk ? "" : "nginx not running? (check /var/run/nginx.pid)");
        }
    }

    static Path base;
    static FakeCloudflare cf;
    static FakeNginx nginx;
    static List<CloudflareAccount> account;
    static final String Z1 = id(0xE1), Z2 = id(0xE2);

    static void write(Path p, String text) throws Exception {
        Files.createDirectories(p.getParent());
        Files.writeString(p, text, StandardCharsets.UTF_8);
    }

    static String conf(String... names) {
        return "server {\n    listen 80;\n    server_name " + String.join(" ", names) + ";\n    return 301 https://$host$request_uri;\n}\n"
             + "server {\n    listen 443 ssl;\n    server_name " + String.join(" ", names) + ";\n    root /home/panel/" + names[0] + "/public_html;\n}\n";
    }

    static void delete(Path p) throws Exception {
        if (p == null || !Files.exists(p)) return;
        try (Stream<Path> s = Files.walk(p)) {
            for (Path x : s.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(x);
        }
    }

    /** A fresh situation: two virtual hosts, a site with its files, a Cloudflare account. */
    static void prepare() throws Exception {
        delete(base);
        base = Files.createTempDirectory("vhost-test");
        VirtualHost.vhosts = base.resolve("configurations_files/vhosts");
        VirtualHost.archive = base.resolve("configurations_files/vhosts_deleted");
        VirtualHost.sites = base;
        // The site's user (none here) and its folder closed at the deletion (VHOST-OVERHAUL.md stage 5): the test's, never the server's.
        SiteUser.sites = base;
        SiteUser.passwd = Files.writeString(base.resolve("passwd"), "root:*:0:0:Charlie &:/root:/bin/sh\n");
        Files.createDirectories(VirtualHost.vhosts);

        write(VirtualHost.vhosts.resolve("blog.example.com.conf"),
                conf("blog.example.com", "www.blog.example.com", "old.example.com", "example.com", "shared.example.com", "foo.notcf.net", "*.blog.example.com", "_"));
        write(VirtualHost.vhosts.resolve("blog.example.com.conf.backup.1700000000000"), "old copy\n");
        write(VirtualHost.vhosts.resolve("shop.example.com.conf"), conf("shop.example.com", "shared.example.com"));
        // The site: everything must stay.
        write(base.resolve("blog.example.com/public_html/index.php"), "<?php echo 'my site';\n");
        write(base.resolve("blog.example.com/public_html/uploads/photo.jpg"), "JPEG");
        write(base.resolve("blog.example.com/ssl/blog.example.com.key"), "-----BEGIN PRIVATE KEY-----\nXYZ\n-----END PRIVATE KEY-----\n");
        write(base.resolve("blog.example.com/ssl/blog.example.com.crt"), "-----BEGIN CERTIFICATE-----\nABC\n-----END CERTIFICATE-----\n");
        write(base.resolve("blog.example.com/logs/blog.example.com.access.log"), "GET / 200\n");

        cf = new FakeCloudflare();
        cf.zone.put("tok-1", new ArrayList<>(List.of(new CloudflareManager.Zone(Z1, "example.com"), new CloudflareManager.Zone(Z2, "other.org"))));
        List<DnsRecord> recs = new ArrayList<>();
        recs.add(new DnsRecord(id(1), "A", "blog.example.com", "203.0.113.5", true, 1));
        recs.add(new DnsRecord(id(2), "CNAME", "www.blog.example.com", "blog.example.com", true, 1));
        recs.add(new DnsRecord(id(3), "A", "old.example.com", "198.51.100.7", false, 300));
        recs.add(new DnsRecord(id(4), "TXT", "blog.example.com", "v=spf1 -all", false, 1));
        recs.add(new DnsRecord(id(5), "A", "example.com", "203.0.113.5", true, 1));
        recs.add(new DnsRecord(id(6), "A", "shared.example.com", "203.0.113.5", true, 1));
        recs.add(new DnsRecord(id(7), "MX", "example.com", "mail.example.com", false, 1));
        cf.record.put(Z1, recs);

        CloudflareAccount a = new CloudflareAccount();
        a.id = 1; a.label = "Main"; a.apiToken = "tok-1";
        account = List.of(a);

        nginx = new FakeNginx();
        nginx.vhostsSeen = VirtualHost.vhosts;
        VirtualHost.nginx = nginx;
        // Cloudflare is the work part's (SITES-OUT-OF-ROOT.md stage 6b): its side answers here, through JSON as over its
        // socket, with this fake Cloudflare and these accounts; root's side checks what comes back.
        CloudflareDns.cf = cf;
        CloudflareDns.accounts = () -> account;
        CloudflareDns.localAddresses = () -> Set.of(InetAddress.ofLiteral("203.0.113.5"), InetAddress.ofLiteral("10.0.0.5"));
        asks = 0;
        CloudflareDns.work = (args, seconds) -> {
            asks++;
            return CloudflareDnsTest.overTheSocket(args);
        };
    }

    /** The questions root asked the work part. */
    static int asks;

    static JSONObject recordOf(JSONArray records, String name, String kind) {
        for (int i = 0; i < records.length(); i++) {
            JSONObject r = records.getJSONObject(i);
            if (r.getString("name").equals(name) && r.getString("type").equals(kind)) return r;
        }
        return null;
    }

    /** How many records have that decision. */
    static int count(JSONArray records, boolean remove) {
        int n = 0;
        for (int i = 0; i < records.length(); i++) if (records.getJSONObject(i).getBoolean("remove") == remove) n++;
        return n;
    }

    static boolean contains(JSONArray a, String s) {
        for (int i = 0; i < a.length(); i++) if (String.valueOf(a.get(i)).contains(s)) return true;
        return false;
    }

    static List<Path> archives() throws Exception {
        if (!Files.isDirectory(VirtualHost.archive)) return List.of();
        try (Stream<Path> s = Files.list(VirtualHost.archive)) { return s.sorted().toList(); }
    }

    public static void main(String[] args) throws Exception {
        I18n.setProcessLanguage("en");

        System.out.println("\n== names: only what exists, nothing that leaves the folder ==");
        prepare();
        check("list: the two virtual hosts, without backup copies", VirtualHost.inventory().equals(List.of("blog.example.com", "shop.example.com")));
        write(VirtualHost.vhosts.resolve("odd name.conf"), "x");
        write(VirtualHost.vhosts.resolve("x.backup.conf"), "x");
        Files.createDirectories(VirtualHost.vhosts.resolve("folder.conf"));
        check("list: names with spaces, copies and folders are left out", VirtualHost.inventory().equals(List.of("blog.example.com", "shop.example.com")));
        for (String no : new String[] { "..", ".", "../..", "../../etc", "blog.example.com/../shop.example.com", "/etc/passwd",
                "blog.example.com.conf", "", "blog example", "a;rm -rf", "Blog.Example.com", null }) {
            check("does not exist: " + no, !VirtualHost.exists(no));
        }
        check("exists: blog.example.com", VirtualHost.exists("blog.example.com"));

        System.out.println("\n== server_name: exact names only ==");
        List<String> names = VirtualHost.servedNames(
                "server {\n  server_name  Blog.Example.com www.blog.example.com\n      alias.example.com;\n"
              + "  # server_name commented.example.com;\n  server_name _ *.example.com .example.org ~^(?<s>.+)\\.x\\.com$ ok.example.com;\n}\n");
        check("every block, in lower case, even across several lines: " + names,
                names.equals(List.of("blog.example.com", "www.blog.example.com", "alias.example.com", "ok.example.com")));

        System.out.println("\n== preview with sync on ==");
        VirtualHost.Reply a = VirtualHost.deletionPreview("blog.example.com", true);
        JSONObject c = a.body();
        check("answers 200, and says it syncs", a.status() == 200 && c.getBoolean("success") && c.getBoolean("cloudflareSync"));
        check("the site's folder is shown and exists", c.getString("folder").endsWith("/blog.example.com") && c.getBoolean("folderExists"));
        JSONObject dns = c.getJSONObject("dns");
        JSONArray records = dns.getJSONArray("record");
        JSONObject aBlog = recordOf(records, "blog.example.com", "A");
        JSONObject cnameWww = recordOf(records, "www.blog.example.com", "CNAME");
        JSONObject aOld = recordOf(records, "old.example.com", "A");
        JSONObject atApex = recordOf(records, "example.com", "A");
        check("A blog -> this server: removed", aBlog != null && aBlog.getBoolean("remove") && aBlog.getBoolean("pointsHere"));
        check("CNAME www -> blog: removed, and it does not keep blog (it goes away with it)", cnameWww != null && cnameWww.getBoolean("remove"));
        check("A old -> another server: stays, and says why", aOld != null && !aOld.getBoolean("remove")
                && aOld.getString("reason").contains(I18n.tr("server.vhost.dns.pointsElsewhere", Map.of("target", "198.51.100.7"))));
        check("the zone apex, which nobody uses: now removed", atApex != null && atApex.getBoolean("remove"));
        check("a name served by another virtual host is not proposed", recordOf(records, "shared.example.com", "A") == null
                && contains(dns.getJSONArray("skipped"), "shop.example.com"));
        check("the name's TXT stays, and it is reported", contains(dns.getJSONArray("others"), "TXT") && recordOf(records, "blog.example.com", "TXT") == null);
        check("a name outside Cloudflare is reported", dns.getJSONArray("unmanaged").toList().equals(List.of("foo.notcf.net")));
        check("no wildcard and no _", recordOf(records, "*.blog.example.com", "A") == null && !contains(dns.getJSONArray("skipped"), "*"));
        check("four records proposed, three to remove", records.length() == 4 && count(records, true) == 3);
        check("the server's addresses are shown", dns.getJSONArray("addresses").toList().contains("203.0.113.5"));
        check("the preview changes nothing", Files.exists(VirtualHost.vhosts.resolve("blog.example.com.conf")) && archives().isEmpty() && cf.deleted.isEmpty());
        check("a single call for the account's zones", cf.zoneCalls == 1);

        System.out.println("\n== preview with sync off ==");
        cf.calls = 0;
        asks = 0;
        a = VirtualHost.deletionPreview("blog.example.com", false);
        check("says it does not sync, and proposes no records", !a.body().getBoolean("cloudflareSync")
                && a.body().getJSONObject("dns").getJSONArray("record").isEmpty());
        check("Cloudflare is not even called, nor the work part asked", cf.calls == 0 && asks == 0);

        System.out.println("\n== deletion with sync on ==");
        nginx.vhostToWatch = "blog.example.com";
        VirtualHost.Reply e = VirtualHost.delete("blog.example.com", true);
        JSONObject r = e.body();
        check("answers 200, success", e.status() == 200 && r.getBoolean("success") && r.getBoolean("cloudflareSync"));
        check("nginx -t already runs without the file", nginx.probes == 1 && !nginx.confPresentAtTest);
        check("nginx reloaded", nginx.reloads == 1 && r.getJSONObject("reload").getBoolean("ok"));
        check("the configuration is no longer among nginx's", !Files.exists(VirtualHost.vhosts.resolve("blog.example.com.conf")));
        check("nor its backup copy", !Files.exists(VirtualHost.vhosts.resolve("blog.example.com.conf.backup.1700000000000")));
        List<Path> arch = archives();
        check("one archive folder with the name and the UTC date", arch.size() == 1
                && arch.get(0).getFileName().toString().matches("blog\\.example\\.com-\\d{8}T\\d{6}Z"));
        Path folder = arch.get(0);
        check("inside: the whole configuration", Files.readString(folder.resolve("blog.example.com.conf")).contains("server_name blog.example.com"));
        check("inside: the backup copy", Files.exists(folder.resolve("blog.example.com.conf.backup.1700000000000")));
        check("the site stays: index.php", Files.readString(base.resolve("blog.example.com/public_html/index.php")).contains("my site"));
        check("the site stays: uploads, key, certificate, log",
                Files.exists(base.resolve("blog.example.com/public_html/uploads/photo.jpg"))
                && Files.exists(base.resolve("blog.example.com/ssl/blog.example.com.key"))
                && Files.exists(base.resolve("blog.example.com/ssl/blog.example.com.crt"))
                && Files.exists(base.resolve("blog.example.com/logs/blog.example.com.access.log")));
        check("the other virtual host is not touched", Files.exists(VirtualHost.vhosts.resolve("shop.example.com.conf")));
        check("all the site's records deleted: A blog, CNAME www, A apex", cf.deleted.equals(List.of(id(1), id(2), id(5))));
        check("and it says what stays and why: A old", r.getJSONArray("remaining").length() == 1
                && r.getJSONArray("remaining").getJSONObject(0).getString("name").equals("old.example.com"));
        // Read only if written: a deletion that wrote none fails the checks below instead of ending the test.
        Path savedFile = folder.resolve("dns-deleted.json");
        JSONObject saved = Files.isRegularFile(savedFile) ? new JSONObject(Files.readString(savedFile)) : new JSONObject();
        JSONArray savedRecords = saved.optJSONArray("record");
        check("the deleted records are written next to the configuration, to put them back", savedRecords != null
                && savedRecords.length() == 3 && savedRecords.getJSONObject(0).getString("content").equals("203.0.113.5"));
        check("the date is in UTC", saved.optString("deleted_utc").endsWith("Z"));
        check("still on Cloudflare: old, TXT, shared, MX", cf.record.get(Z1).size() == 4);
        check("deleting it again: it no longer exists", VirtualHost.delete("blog.example.com", true).status() == 404);

        System.out.println("\n== deletion with sync off ==");
        prepare();
        e = VirtualHost.delete("blog.example.com", false);
        check("deleted, without calling Cloudflare nor asking the work part", e.status() == 200 && e.body().getBoolean("success")
                && !e.body().getBoolean("cloudflareSync") && cf.calls == 0 && asks == 0 && cf.deleted.isEmpty());
        check("the configuration is in the archive", !Files.exists(VirtualHost.vhosts.resolve("blog.example.com.conf")) && archives().size() == 1);

        System.out.println("\n== whatever depends on a name keeps it ==");
        prepare();
        List<DnsRecord> zone = cf.record.get(Z1);
        zone.add(new DnsRecord(id(20), "TXT", "example.com", "\"v=spf1 a mx \" \"-all\"", false, 1));
        records = VirtualHost.deletionPreview("blog.example.com", true).body().getJSONObject("dns").getJSONArray("record");
        atApex = recordOf(records, "example.com", "A");
        check("SPF of the apex with \"a\" (even split into two strings): the apex stays",
                !atApex.getBoolean("remove") && atApex.getString("reason").contains(I18n.tr("server.vhost.dns.spfA", Map.of("name", "example.com"))));
        prepare();
        cf.record.get(Z1).add(new DnsRecord(id(21), "MX", "example.com", "example.com", false, 1));
        atApex = recordOf(VirtualHost.deletionPreview("blog.example.com", true).body()
                .getJSONObject("dns").getJSONArray("record"), "example.com", "A");
        check("an MX pointing to the apex: it stays, for the mail", !atApex.getBoolean("remove") && atApex.getString("reason").contains("MX"));
        prepare();
        cf.record.get(Z1).add(new DnsRecord(id(22), "CNAME", "autoconfig.example.com", "blog.example.com.", false, 1));
        records = VirtualHost.deletionPreview("blog.example.com", true).body().getJSONObject("dns").getJSONArray("record");
        aBlog = recordOf(records, "blog.example.com", "A");
        check("a CNAME that stays points to blog: blog stays", !aBlog.getBoolean("remove")
                && aBlog.getString("reason").contains(I18n.tr("server.vhost.dns.cnameTarget", Map.of("name", "autoconfig.example.com"))));
        check("but www, which belongs to the site, is removed anyway", recordOf(records, "www.blog.example.com", "CNAME").getBoolean("remove"));
        prepare();
        cf.record.get(Z1).add(new DnsRecord(id(23), "SRV", "_imaps._tcp.example.com", "1 993 blog.example.com", false, 1));
        aBlog = recordOf(VirtualHost.deletionPreview("blog.example.com", true).body()
                .getJSONObject("dns").getJSONArray("record"), "blog.example.com", "A");
        check("an SRV pointing to blog: blog stays", !aBlog.getBoolean("remove") && aBlog.getString("reason").contains("SRV"));
        prepare();
        // Chained: an MX points to x.blog, which belongs to the site and is a CNAME to blog. x.blog
        // stays for the MX, and by staying it keeps blog.
        write(VirtualHost.vhosts.resolve("blog.example.com.conf"), conf("blog.example.com", "x.blog.example.com"));
        cf.record.get(Z1).removeIf(x -> x.id.equals(id(2)));   // www no longer belongs to the site: it would keep blog on its own
        cf.record.get(Z1).add(new DnsRecord(id(24), "CNAME", "x.blog.example.com", "blog.example.com", true, 1));
        cf.record.get(Z1).add(new DnsRecord(id(25), "MX", "blog.example.com", "x.blog.example.com", false, 1));
        records = VirtualHost.deletionPreview("blog.example.com", true).body().getJSONObject("dns").getJSONArray("record");
        check("chained: x.blog stays for the MX, and keeps blog", !recordOf(records, "x.blog.example.com", "CNAME").getBoolean("remove")
                && !recordOf(records, "blog.example.com", "A").getBoolean("remove")
                && recordOf(records, "blog.example.com", "A").getString("reason").contains("x.blog.example.com"));
        e = VirtualHost.delete("blog.example.com", true);
        check("and the deletion does not touch them", e.status() == 200 && !cf.deleted.contains(id(1)) && !cf.deleted.contains(id(24)));

        System.out.println("\n== nginx -t fails without the file: everything is put back ==");
        prepare();
        String before = Files.readString(VirtualHost.vhosts.resolve("blog.example.com.conf"));
        nginx.testOk = false;
        e = VirtualHost.delete("blog.example.com", true);
        check("answers 409, not success", e.status() == 409 && !e.body().getBoolean("success"));
        check("the refusal says everything is as it was, in \"error\"", e.body().optString("error").contains(I18n.tr("server.vhost.nothingDeleted")));
        check("nginx's output reaches the page, without its paths (rule r19: the file's name only)", e.body().getString("output").contains("nginx.conf test failed")
                && !e.body().getString("output").contains("/usr/local/etc"));
        check("the configuration is back in place, identical",
                Files.readString(VirtualHost.vhosts.resolve("blog.example.com.conf")).equals(before));
        check("the backup copy too", Files.exists(VirtualHost.vhosts.resolve("blog.example.com.conf.backup.1700000000000")));
        check("no archive folder left", archives().isEmpty());
        check("no reload", nginx.reloads == 0);
        check("Cloudflare not touched", cf.deleted.isEmpty());

        System.out.println("\n== the reload fails: removed anyway, and reported ==");
        prepare();
        nginx.reloadOk = false;
        e = VirtualHost.delete("blog.example.com", true);
        check("success, but reload.ok false, with the output", e.body().getBoolean("success")
                && !e.body().getJSONObject("reload").getBoolean("ok")
                && e.body().getJSONObject("reload").getString("output").contains("not running? (check nginx.pid)")
                && !e.body().getJSONObject("reload").getString("output").contains("/var/run"));
        check("the configuration is in the archive", !Files.exists(VirtualHost.vhosts.resolve("blog.example.com.conf")) && archives().size() == 1);
        check("the site's records are deleted", cf.deleted.equals(List.of(id(1), id(2), id(5))));

        System.out.println("\n== Cloudflare does not answer: with sync on nothing is touched ==");
        prepare();
        cf.zonesInError.add("tok-1");
        e = VirtualHost.delete("blog.example.com", true);
        check("answers 502, and suggests turning sync off", e.status() == 502
                && fits(e.body().optString("error"), "server.vhost.cfFailed") && !e.body().has("message"));
        check("configuration in place, no archive, nginx not called",
                Files.exists(VirtualHost.vhosts.resolve("blog.example.com.conf")) && archives().isEmpty() && nginx.probes == 0);
        JSONArray noAnswer = VirtualHost.deletionPreview("blog.example.com", true).body().getJSONObject("dns").getJSONArray("errors");
        check("the preview says so, without calling the names 'unmanaged' (" + noAnswer + ")", contains(noAnswer,
                I18n.tr("server.vhost.dns.unknownZone", Map.of("name", "blog.example.com")))
                && VirtualHost.deletionPreview("blog.example.com", true).body().getJSONObject("dns").getJSONArray("unmanaged").isEmpty());
        check("  and which account did not answer, with Cloudflare's words", contains(noAnswer,
                I18n.tr("server.vhost.dns.accountError", Map.of("account", "Main", "error", "Authentication error"))));
        e = VirtualHost.delete("blog.example.com", false);
        check("with sync off the virtual host is deleted anyway", e.status() == 200 && cf.deleted.isEmpty());
        prepare();
        cf.namesInError.add("old.example.com");
        JSONObject dnsErr = VirtualHost.deletionPreview("blog.example.com", true).body().getJSONObject("dns");
        check("a name that does not answer is among the errors, the others are proposed",
                contains(dnsErr.getJSONArray("errors"), "old.example.com: timeout") && recordOf(dnsErr.getJSONArray("record"), "blog.example.com", "A") != null);
        e = VirtualHost.delete("blog.example.com", true);
        check("and with any error nothing is deleted", e.status() == 502 && Files.exists(VirtualHost.vhosts.resolve("blog.example.com.conf")));
        prepare();
        cf.wholeZonesInError.add(Z1);
        dnsErr = VirtualHost.deletionPreview("blog.example.com", true).body().getJSONObject("dns");
        check("the zone cannot be read whole: an error, and nothing is removed without checking what points to it",
                contains(dnsErr.getJSONArray("errors"), I18n.tr("server.vhost.dns.zoneUnreadable", Map.of("zone", "example.com", "error", "rate limited"))) && count(dnsErr.getJSONArray("record"), true) == 0);
        e = VirtualHost.delete("blog.example.com", true);
        check("and the deletion does not start", e.status() == 502 && cf.deleted.isEmpty() && Files.exists(VirtualHost.vhosts.resolve("blog.example.com.conf")));

        System.out.println("\n== without a Cloudflare account ==");
        prepare();
        account = List.of();
        a = VirtualHost.deletionPreview("blog.example.com", true);
        check("the preview says zero accounts and does not call Cloudflare", a.body().getJSONObject("dns").getInt("account") == 0 && cf.calls == 0);
        e = VirtualHost.delete("blog.example.com", true);
        check("the deletion works without Cloudflare", e.status() == 200 && cf.calls == 0);

        System.out.println("\n== behind a NAT: where it points is unknown, and with sync it is removed ==");
        prepare();
        CloudflareDns.localAddresses = () -> Set.of(InetAddress.ofLiteral("10.0.0.5"), InetAddress.ofLiteral("fd00::5"));
        records = VirtualHost.deletionPreview("blog.example.com", true).body().getJSONObject("dns").getJSONArray("record");
        aBlog = recordOf(records, "blog.example.com", "A");
        check("A blog: pointsHere null, the note says so, but it is removed (it is not known to point elsewhere)",
                aBlog.isNull("pointsHere") && aBlog.getBoolean("remove")
                && aBlog.getString("note").contains(I18n.tr("server.vhost.dns.unknownIfHere", Map.of("target", "203.0.113.5"))));
        check("A old: unknown too, and removed", recordOf(records, "old.example.com", "A").getBoolean("remove"));

        System.out.println("\n== a CNAME to outside: unknown, removed ==");
        prepare();
        cf.record.get(Z1).add(new DnsRecord(id(8), "CNAME", "cdn.blog.example.com", "lb.provider.net", true, 1));
        write(VirtualHost.vhosts.resolve("blog.example.com.conf"), conf("blog.example.com", "cdn.blog.example.com"));
        records = VirtualHost.deletionPreview("blog.example.com", true).body().getJSONObject("dns").getJSONArray("record");
        JSONObject cdn = recordOf(records, "cdn.blog.example.com", "CNAME");
        check("alias of lb.provider.net: can't tell, and removed", cdn.isNull("pointsHere") && cdn.getBoolean("remove") && cdn.getString("note").contains("lb.provider.net"));

        System.out.println("\n== the work part's lies about the plan: a wrong answer, nothing proposed, nothing deleted ==");
        String badAnswer = I18n.tr("server.work.badAnswer");
        Map<String, java.util.function.UnaryOperator<JSONObject>> lies = new java.util.LinkedHashMap<>();
        lies.put("a record of a name not asked", plan -> { plan.getJSONArray("records").getJSONObject(0).put("name", "mail.example.com"); return plan; });
        lies.put("a record of a name outside its zone", plan -> { plan.getJSONArray("records").getJSONObject(0).put("zoneName", "other.org"); return plan; });
        lies.put("a content that is not an address", plan -> { plan.getJSONArray("records").getJSONObject(0).put("content", "203.0.113.5; rm -rf /"); return plan; });
        lies.put("an A with an IPv6 address", plan -> { plan.getJSONArray("records").getJSONObject(0).put("type", "A").put("content", "2001:db8::1"); return plan; });
        lies.put("an MX", plan -> { plan.getJSONArray("records").getJSONObject(0).put("type", "MX"); return plan; });
        lies.put("removed, and a reason to stay", plan -> { plan.getJSONArray("records").getJSONObject(0).put("remove", true)
                .put("reason", new JSONObject().put("key", "server.vhost.dns.uncheckedPointers")); return plan; });
        lies.put("kept, without a reason", plan -> { plan.getJSONArray("records").getJSONObject(0).put("remove", false).put("reason", JSONObject.NULL); return plan; });
        lies.put("a note with a key not a note's", plan -> { plan.getJSONArray("records").getJSONObject(0).put("note", new JSONObject().put("key", "server.vhost.deleted")); return plan; });
        lies.put("a reason within a reason not expected", plan -> { plan.getJSONArray("records").getJSONObject(0).put("remove", false)
                .put("reason", new JSONObject().put("key", "server.vhost.dns.wouldBreak").put("reason", new JSONObject().put("key", "server.vhost.notFound"))); return plan; });
        lies.put("account 0", plan -> { plan.getJSONArray("records").getJSONObject(0).put("account", 0); return plan; });
        lies.put("an account as text", plan -> { plan.getJSONArray("records").getJSONObject(0).put("account", "1"); return plan; });
        lies.put("a record id not one", plan -> { plan.getJSONArray("records").getJSONObject(0).put("id", "../" + id(1)); return plan; });
        lies.put("a zone id not one", plan -> { plan.getJSONArray("records").getJSONObject(0).put("zone", "zone-1"); return plan; });
        lies.put("proxied as text", plan -> { plan.getJSONArray("records").getJSONObject(0).put("proxied", "true"); return plan; });
        lies.put("a TTL of 0", plan -> { plan.getJSONArray("records").getJSONObject(0).put("ttl", 0); return plan; });
        lies.put("pointsHere as text", plan -> { plan.getJSONArray("records").getJSONObject(0).put("pointsHere", "yes"); return plan; });
        lies.put("an address of the server that is not one", plan -> { plan.getJSONArray("addresses").put("203.0.113.5<script>"); return plan; });
        lies.put("an error with a key not an error's", plan -> { plan.getJSONArray("errors").put(new JSONObject().put("key", "server.vhost.dns.pointsHere")); return plan; });
        lies.put("an error that is text", plan -> { plan.getJSONArray("errors").put("<b>Cloudflare is down</b>"); return plan; });
        lies.put("a name unmanaged not asked", plan -> { plan.getJSONArray("unmanaged").put("bank.example.net"); return plan; });
        lies.put("another kind of record of a name not asked", plan -> { plan.getJSONArray("others").put(new JSONObject().put("name", "x.example.net").put("types", new JSONArray().put("TXT"))); return plan; });
        lies.put("another kind that is not a type", plan -> { plan.getJSONArray("others").put(new JSONObject().put("name", "blog.example.com").put("types", new JSONArray().put("<b>"))); return plan; });
        lies.put("the accounts as text", plan -> plan.put("accounts", "1"));
        lies.put("the records missing", plan -> { plan.remove("records"); return plan; });
        for (Map.Entry<String, java.util.function.UnaryOperator<JSONObject>> l : lies.entrySet()) {
            prepare();
            CloudflareDns.work = (args2, seconds) -> {
                asks++;
                JSONObject honest = CloudflareDnsTest.overTheSocket(args2);
                return args2.optString("op").equals("site_plan") ? l.getValue().apply(honest) : honest;
            };
            JSONObject lied = VirtualHost.deletionPreview("blog.example.com", true).body().getJSONObject("dns");
            VirtualHost.Reply refused = VirtualHost.delete("blog.example.com", true);
            check("  " + l.getKey() + ": the preview says a wrong answer and proposes nothing; the deletion 502, nothing touched",
                    lied.getJSONArray("errors").toList().equals(List.of(badAnswer)) && lied.getJSONArray("record").isEmpty()
                            && refused.status() == 502 && Files.exists(VirtualHost.vhosts.resolve("blog.example.com.conf"))
                            && archives().isEmpty() && cf.deleted.isEmpty());
        }

        System.out.println("\n== the work part's lies about a removal: never said removed ==");
        Map<String, JSONObject> removals = new java.util.LinkedHashMap<>();
        removals.put("two results for one record", new JSONObject().put("results", new JSONArray().put(new JSONObject().put("ok", true)).put(new JSONObject().put("ok", true))));
        removals.put("ok as text", new JSONObject().put("results", new JSONArray().put(new JSONObject().put("ok", "true"))));
        removals.put("no results", new JSONObject());
        removals.put("not removed, with a key not its", new JSONObject().put("results", new JSONArray().put(new JSONObject().put("ok", false).put("why", new JSONObject().put("key", "server.vhost.deleted")))));
        for (Map.Entry<String, JSONObject> l : removals.entrySet()) {
            prepare();
            CloudflareDns.work = (args2, seconds) -> {
                asks++;
                return args2.optString("op").equals("site_remove") ? new JSONObject(l.getValue().toString()) : CloudflareDnsTest.overTheSocket(args2);
            };
            JSONObject done = VirtualHost.delete("blog.example.com", true).body();
            JSONArray outcomes = done.getJSONArray("dns");
            boolean noneOk = true, allSaid = true;
            for (int i = 0; i < outcomes.length(); i++) {
                noneOk &= !outcomes.getJSONObject(i).getBoolean("ok");
                allSaid &= outcomes.getJSONObject(i).getString("message").equals(badAnswer);
            }
            check("  " + l.getKey() + ": each record said not removed, with a wrong answer; none listed as deleted",
                    done.getBoolean("success") && outcomes.length() == 3 && noneOk && allSaid
                            && !Files.exists(archives().get(0).resolve("dns-deleted.json")));
        }
        prepare();
        CloudflareDns.work = (args2, seconds) -> {
            asks++;
            return args2.optString("op").equals("site_remove")
                    ? new JSONObject().put("results", new JSONArray().put(new JSONObject().put("ok", false).put("why", "busy\u0007<b>")))
                    : CloudflareDnsTest.overTheSocket(args2);
        };
        JSONArray busy = VirtualHost.delete("blog.example.com", true).body().getJSONArray("dns");
        JSONObject busyFirst = busy.optJSONObject(0);
        check("  Cloudflare's own words: made printable", busyFirst != null && busyFirst.optString("message").equals("busy?<b>"));
        // The work part in Italian, root in English: a reason of the panel's own travels as its key and values.
        prepare();
        cf.deleteRefusal = CloudflareManager.Reason.of("server.cfw.error", Map.of("kind", "SocketTimeoutException"));
        CloudflareDns.work = (args2, seconds) -> {
            asks++;
            if (!args2.optString("op").equals("site_remove")) return CloudflareDnsTest.overTheSocket(args2);
            return new JSONObject(I18n.inLanguage("it", () -> CloudflareDnsTest.overTheSocketText(args2)));
        };
        JSONArray unreachedRemoval = I18n.inLanguage("en", () -> VirtualHost.delete("blog.example.com", true).body()).getJSONArray("dns");
        String unreached = I18n.t("en", "server.cfw.error", Map.of("kind", "SocketTimeoutException"));
        boolean eachUnreached = unreachedRemoval.length() == 3;
        for (int i = 0; i < unreachedRemoval.length(); i++)
            eachUnreached &= !unreachedRemoval.getJSONObject(i).getBoolean("ok") && unreachedRemoval.getJSONObject(i).getString("message").equals(unreached);
        check("  Cloudflare never answering a removal: each record said in root's language from the reason's key, never the work part's text ("
                + unreachedRemoval.optJSONObject(0) + ")", eachUnreached && cf.deleted.isEmpty());
        prepare();
        CloudflareDns.work = (args2, seconds) -> {
            asks++;
            if (args2.optString("op").equals("site_remove")) {
                cf.record.get(Z1).replaceAll(x -> x.id.equals(id(1)) ? new DnsRecord(id(1), "A", "blog.example.com", "203.0.113.9", true, 1) : x);
            }
            return CloudflareDnsTest.overTheSocket(args2);
        };
        JSONArray changedSince = VirtualHost.delete("blog.example.com", true).body().getJSONArray("dns");
        JSONObject blogOutcome = recordOf(changedSince, "blog.example.com", "A");
        check("  a record changed at Cloudflare after the plan: not removed, said", blogOutcome != null && !blogOutcome.getBoolean("ok")
                && blogOutcome.getString("message").equals(I18n.tr("server.vhost.dns.changedSince")) && !cf.deleted.contains(id(1)));
        prepare();
        CloudflareDns.work = (args2, seconds) -> {
            asks++;
            if (args2.optString("op").equals("site_remove")) throw new java.io.IOException("closed");
            return CloudflareDnsTest.overTheSocket(args2);
        };
        JSONArray unanswered = VirtualHost.delete("blog.example.com", true).body().getJSONArray("dns");
        check("  the work part not answering a removal: each said not answered", unanswered.length() == 3
                && unanswered.getJSONObject(0).getString("message").equals(I18n.tr("server.work.noAnswer")) && cf.deleted.isEmpty());

        System.out.println("\n== the work part not answering the plan, the other sites not read ==");
        prepare();
        CloudflareDns.work = (args2, seconds) -> { asks++; throw new java.io.IOException("closed"); };
        JSONObject silent = VirtualHost.deletionPreview("blog.example.com", true).body().getJSONObject("dns");
        check("not answering: said, nothing proposed; the deletion 502", silent.getJSONArray("errors").toList().equals(List.of(I18n.tr("server.work.noAnswer")))
                && silent.getJSONArray("record").isEmpty() && VirtualHost.delete("blog.example.com", true).status() == 502 && archives().isEmpty());
        prepare();
        Files.write(VirtualHost.vhosts.resolve("shop.example.com.conf"), new byte[] { (byte) 0xff, (byte) 0xfe, 's', (byte) 0xc3 });
        JSONObject unread = VirtualHost.deletionPreview("blog.example.com", true).body().getJSONObject("dns");
        check("another site's file not read: no name asked about, none proposed, said (" + unread.getJSONArray("errors") + ")",
                unread.getJSONArray("record").isEmpty() && contains(unread.getJSONArray("errors"), I18n.tr("server.vhost.dns.othersUnread")));
        check("  and the deletion does not start", VirtualHost.delete("blog.example.com", true).status() == 502 && cf.deleted.isEmpty()
                && Files.exists(VirtualHost.vhosts.resolve("blog.example.com.conf")));

        System.out.println("\n== two deletions of the same name in the same second ==");
        prepare();
        VirtualHost.delete("blog.example.com", false);
        write(VirtualHost.vhosts.resolve("blog.example.com.conf"), conf("blog.example.com"));
        VirtualHost.delete("blog.example.com", false);
        List<Path> two = archives();
        check("two distinct archive folders: " + two.stream().map(p -> p.getFileName().toString()).toList(), two.size() == 2);

        System.out.println("\n== odd names: nothing reaches the disk ==");
        prepare();
        for (String no : new String[] { "..", "../..", "../../etc", "blog.example.com/..", "x/../../y" }) {
            check("delete(" + no + ") -> 404", VirtualHost.delete(no, true).status() == 404);
        }
        check("nothing moved, nginx never called", archives().isEmpty() && nginx.probes == 0
                && Files.exists(VirtualHost.vhosts.resolve("blog.example.com.conf")) && Files.exists(base.resolve("blog.example.com/public_html/index.php")));

        delete(base);
        System.out.println("\n" + (failed == 0 ? "ALL GREEN" : failed + " CHECKS FAILED"));
        if (failed > 0) System.exit(1);
    }
}
