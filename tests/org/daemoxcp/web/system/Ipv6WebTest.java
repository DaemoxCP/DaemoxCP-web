package org.daemoxcp.web.system;

import org.daemoxcp.web.cloudflare.CloudflareManager;
import org.daemoxcp.web.cloudflare.CloudflareManager.DnsRecord;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * IPv6 in the web panel (26/11/2026), without network and without nginx: the folders are temporary, nginx and
 * Cloudflare are fakes.
 *
 * <ol>
 *   <li>The virtual hosts listen on IPv6 too: the IPv6 twin of every "listen 443 ...;" line, and the startup step
 *       that adds it, tests nginx and puts every file back when nginx -t fails.</li>
 *   <li>Which families listen on a port, read from sockstat.</li>
 *   <li>A subdomain gets every address record of its parent; an A does not block an AAAA; only public addresses.</li>
 *   <li>MySQL's "Remote connections" listens on both families.</li>
 *   <li>A session goes on when the browser's address changes.</li>
 * </ol>
 *
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.Ipv6WebTest
 */
public class Ipv6WebTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    public static void main(String[] args) throws Exception {
        vhosts();
        listening();
        subdomains();
        mysql();
        sessions();
        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static void vhosts() throws Exception {
        System.out.println("== 1. The virtual hosts on IPv6 too ==");
        SiteConfig.Settings s = new SiteConfig.Settings("", 0, "production", null);
        String on = SiteConfig.render("shop.example.com", s, new SiteConfig.Env(Path.of("/home/panel"), true, false));
        String off = SiteConfig.render("shop.example.com", s, new SiteConfig.Env(Path.of("/home/panel"), false, false));
        check("a kernel with IPv6: listen [::]:443 ssl; right after listen 443 ssl;", on.contains("    listen 443 ssl;\n    listen [::]:443 ssl;\n    http2 on;\n    server_name"));
        check("  without IPv6: IPv4 only, nothing else different", !off.contains("[::]") && on.replace("    listen [::]:443 ssl;\n", "").equals(off));
        check("the files already on the server follow the kernel at the start (SiteConfig.ensureAtBoot, SiteConfigTest section 6)",
                Files.readString(Path.of("src/main/java/org/daemoxcp/web/RootPartStart.java")).contains("SiteConfig.ensureAtBoot();"));
    }

    static void listening() {
        System.out.println("\n== 2. Who listens on which family ==");
        String sockstat = """
                USER     COMMAND    PID   FD  PROTO  LOCAL ADDRESS         FOREIGN ADDRESS
                root     nginx      812   6   tcp4   *:443                 *:*
                root     java       900   20  tcp46  *:2096                *:*
                mysql    mysqld     700   30  tcp4   127.0.0.1:3306        *:*
                root     nginx      812   7   tcp4   *:4430                *:*
                """;
        check("nginx with listen 443 only: IPv4 alone (it said \"listening\")", Listening.families(sockstat, 443).equals(Set.of("4")));
        check("  with its [::]:443 twin: both", Listening.families(sockstat + "root nginx 812 8 tcp6 *:443 *:*\n", 443).equals(Set.of("4", "6")));
        check("a dual-stack socket (tcp46, the panel's Java): both", Listening.families(sockstat, 2096).equals(Set.of("4", "6")));
        check("443 is not 4430, and 3306 is IPv4", !Listening.families(sockstat, 4430).contains("6") && Listening.families(sockstat, 3306).equals(Set.of("4")));
        check("nothing listening: no family", Listening.families(sockstat, 8443).isEmpty() && Listening.families(null, 443).isEmpty());
    }

    static final class FakeCloudflare extends CloudflareManager {
        final Map<String, List<DnsRecord>> byName = new HashMap<>();
        final List<String> created = new ArrayList<>();
        boolean failList = false;
        /** Why listing fails: Cloudflare's words, or the panel's (a key and its values). */
        Reason listFailure = Reason.words("timeout");
        /** When set, a record is not made, for this reason. */
        Reason createFailure = null;
        @Override public RecordList listRecords(String token, String zoneId, String name) {
            if (failList) return new RecordList(false, List.of(), listFailure);
            return new RecordList(true, new ArrayList<>(byName.getOrDefault(name, List.of())), null);
        }
        @Override public RecordOp createRecord(String token, String zoneId, String type, String name, String content, boolean proxied, int ttl) {
            if (createFailure != null) return new RecordOp(false, null, createFailure);
            created.add(type + " " + name + " " + content + (proxied ? " proxied" : " dns-only"));
            byName.computeIfAbsent(name, k -> new ArrayList<>()).add(new DnsRecord("id" + created.size(), type, name, content, proxied, 1));
            return new RecordOp(true, "id" + created.size(), Reason.words("ok"));
        }
    }

    static DnsRecord rec(String type, String name, String content, boolean proxied) {
        return new DnsRecord("r-" + type + content, type, name, content, proxied, 1);
    }

    static void subdomains() {
        System.out.println("\n== 3. A subdomain's records at Cloudflare ==");
        FakeCloudflare cf = new FakeCloudflare();
        cf.byName.put("example.com", new ArrayList<>(List.of(rec("MX", "example.com", "mail.example.com", false), rec("TXT", "example.com", "v=spf1 -all", false),
                rec("AAAA", "example.com", "2001:db8::10", true), rec("A", "example.com", "203.0.113.10", true))));
        SubdomainDns.create(cf, "t", "z", "blog.example.com", true, "");
        check("the parent's A and AAAA, both, each proxied; its MX and TXT are not addresses: " + cf.created,
                cf.created.equals(List.of("AAAA blog.example.com 2001:db8::10 proxied", "A blog.example.com 203.0.113.10 proxied")));

        cf.created.clear();
        cf.byName.put("shop.example.com", new ArrayList<>(List.of(rec("A", "shop.example.com", "203.0.113.20", false))));
        String msg = SubdomainDns.message(SubdomainDns.create(cf, "t", "z", "shop.example.com", true, ""), "shop.example.com");
        check("the subdomain already has its A: the AAAA comes anyway, the A stays as it was: " + cf.created,
                cf.created.equals(List.of("AAAA shop.example.com 2001:db8::10 proxied")) && msg.contains("203.0.113.20"));

        cf.created.clear();
        cf.byName.put("www.example.org", new ArrayList<>(List.of(rec("CNAME", "www.example.org", "example.net", true))));
        SubdomainDns.create(cf, "t", "z", "x.www.example.org", true, "");
        check("a parent that is a CNAME gives a CNAME", cf.created.equals(List.of("CNAME x.www.example.org example.net proxied")));

        cf.created.clear();
        cf.byName.put("api.example.com", new ArrayList<>(List.of(rec("CNAME", "api.example.com", "elsewhere.example.net", false))));
        SubdomainDns.create(cf, "t", "z", "api.example.com", true, "");
        check("a name with a CNAME gets nothing more (a CNAME stands alone)", cf.created.isEmpty());

        cf.created.clear();
        SubdomainDns.create(cf, "t", "z", "v6.example.com", false, "2606:4700:10::6816:1");
        check("a custom IPv6 address: an AAAA, with the parent's proxy setting", cf.created.equals(List.of("AAAA v6.example.com 2606:4700:10::6816:1 proxied")));

        cf.created.clear();
        for (String bad : List.of(":::", "1:2", "12345::", "::1", "fe80::1", "fd00::1", "2001:db8::1", "127.0.0.1", "10.0.0.5",
                "192.168.1.1", "172.16.0.1", "100.64.0.1", "169.254.169.254", "0.0.0.0", "224.0.0.1", "203.0.113.5", "example.com", "1.2.3.4:443", "fe80::1%em0", " 8.8.8.8", "8.8.8.8 ", "2a01:4f8:c17:1::1\n"))
            SubdomainDns.create(cf, "t", "z", "bad.example.com", false, bad);
        check("malformed, loopback, private, link-local, documentation, multicast addresses and names, a space at the edges (refused, never trimmed): no record",
                cf.created.isEmpty());
        check("public ones are taken", SubdomainDns.publicAddress("8.8.8.8") != null && SubdomainDns.publicAddress("2a01:4f8:c17:1::1") != null);

        cf.created.clear();
        check("no address record on the parent: said, nothing created",
                SubdomainDns.message(SubdomainDns.create(cf, "t", "z", "n.nothing.example", true, ""), "n.nothing.example")
                        .equals(org.daemoxcp.web.i18n.I18n.tr("server.vhost.cf.noParentRecord")) && cf.created.isEmpty());
        cf.failList = true;
        String notAnswered = SubdomainDns.message(SubdomainDns.create(cf, "t", "z", "blog.example.com", true, ""), "blog.example.com");
        check("Cloudflare does not answer: said, nothing created (" + notAnswered + ")", notAnswered.startsWith(
                org.daemoxcp.web.i18n.I18n.tr("server.vhost.cf.error", java.util.Map.of("error", "E")).split("E\\)")[0]) && cf.created.isEmpty());
        // A record's failure in the panel's own words: its key sent by the work part (CloudflareDns.why), translated by
        // root in the reader's language, accents kept; a reason that is not one, a wrong answer.
        org.json.JSONObject keyedFail = new org.json.JSONObject().put("made", new org.json.JSONArray()).put("there", new org.json.JSONArray())
                .put("failed", new org.json.JSONArray().put(new org.json.JSONObject().put("type", "A").put("why", CloudflareDns.why(
                        CloudflareManager.Reason.of("server.cfw.exists", java.util.Map.of("type", "A", "name", "x.example.com", "content", "192.0.2.1"))))));
        String keyedInItalian = org.daemoxcp.web.i18n.I18n.inLanguage("it", () -> SubdomainDns.message(keyedFail, "x.example.com"));
        check("a record's failure in the panel's words: in the reader's language, its accents kept (" + keyedInItalian + ")",
                keyedInItalian.contains("A: " + org.daemoxcp.web.i18n.I18n.t("it", "server.cfw.exists",
                        java.util.Map.of("type", "A", "name", "x.example.com", "content", "192.0.2.1"))) && keyedInItalian.contains("\u00e0"));
        // The same through the work part's side (SubdomainDns.create), made while the panel speaks English and read in
        // Italian: a record's failure and a list's, each in the reader's language.
        cf.failList = false;
        cf.createFailure = CloudflareManager.Reason.of("server.cfw.exists", java.util.Map.of("type", "A", "name", "made.example.com", "content", "192.0.2.2"));
        org.json.JSONObject madeInEnglish = org.daemoxcp.web.i18n.I18n.inLanguage("en", () -> SubdomainDns.create(cf, "t", "z", "made.example.com", true, ""));
        cf.createFailure = null;
        String readInItalian = org.daemoxcp.web.i18n.I18n.inLanguage("it", () -> SubdomainDns.message(madeInEnglish, "made.example.com"));
        check("made in English, read in Italian: the record's failure in Italian (" + readInItalian + ")",
                readInItalian.contains(org.daemoxcp.web.i18n.I18n.t("it", "server.cfw.exists",
                        java.util.Map.of("type", "A", "name", "made.example.com", "content", "192.0.2.2"))) && !readInItalian.contains("already exists"));
        cf.failList = true;
        cf.listFailure = CloudflareManager.Reason.of("server.cfw.error", java.util.Map.of("kind", "HttpTimeoutException"));
        org.json.JSONObject listInEnglish = org.daemoxcp.web.i18n.I18n.inLanguage("en", () -> SubdomainDns.create(cf, "t", "z", "made.example.com", true, ""));
        cf.failList = false;
        cf.listFailure = CloudflareManager.Reason.words("timeout");
        String listInItalian = org.daemoxcp.web.i18n.I18n.inLanguage("it", () -> SubdomainDns.message(listInEnglish, "made.example.com"));
        check("  a list's failure too (" + listInItalian + ")", listInItalian.equals(org.daemoxcp.web.i18n.I18n.t("it", "server.vhost.cf.error",
                java.util.Map.of("error", org.daemoxcp.web.i18n.I18n.t("it", "server.cfw.error", java.util.Map.of("kind", "HttpTimeoutException"))))));
        keyedFail.getJSONArray("failed").getJSONObject(0).put("why", new org.json.JSONObject().put("key", "server.acme.noAccount"));
        check("  a failure's reason that is not one: a wrong answer", SubdomainDns.message(keyedFail, "x.example.com")
                .equals(org.daemoxcp.web.i18n.I18n.tr("server.work.badAnswer")));

        List<DnsRecord> a = List.of(rec("A", "n", "203.0.113.1", true));
        check("what blocks a new record: the same type yes, an A does not block an AAAA",
                CloudflareManager.blocking(a, "A") != null && CloudflareManager.blocking(a, "AAAA") == null
                        && CloudflareManager.blocking(a, "CNAME") != null && CloudflareManager.blocking(List.of(), "A") == null);
    }

    static void mysql() {
        System.out.println("\n== 4. MySQL's remote connections ==");
        check("the switch writes *, both families (0.0.0.0 is IPv4 only)", MysqlListen.bindFor(true).equals("*") && MysqlListen.bindFor(false).equals("127.0.0.1"));
        check("  * is not local: pf opens MySQL's port", !MysqlListen.isLocal("*") && MysqlListen.isLocal("127.0.0.1") && MysqlListen.isLocal("::1"));
        String cnf = "[mysqld]\n" + MysqlListen.NETWORK_COMMENT_IPV4 + "\nbind-address = *\n";
        check("the comment above bind-address brought up to date, nothing else changes",
                MysqlListen.withCurrentComment(cnf).equals("[mysqld]\n" + MysqlListen.NETWORK_COMMENT + "\nbind-address = *\n")
                        && MysqlListen.NETWORK_COMMENT.contains("* = every address, IPv4 and IPv6"));
    }

    static void sessions() {
        System.out.println("\n== 5. A session when the browser's address changes ==");
        // A session reads the panel's settings: the panel's database, in the test's folder (database/, tests/README).
        if (org.daemoxcp.web.Main.dbManager == null) {
            org.daemoxcp.web.Main.dbManager = new org.daemoxcp.web.db.DatabaseManager();
            if (org.daemoxcp.web.Main.dbManager.check_tables() < 2) {
                org.daemoxcp.web.Main.dbManager.create_tables();
                org.daemoxcp.web.Main.dbManager.insert_data_default();
            }
        }
        org.daemoxcp.web.webserver.WebSessions s = new org.daemoxcp.web.webserver.WebSessions();
        String code = (String) s.Add_Session("Firefox/140", "2001:db8:1:2::aa")[1];
        check("an IPv6 privacy address that changed: the session goes on",
                s.checkExistingSession(code, "Firefox/140", "2001:db8:1:2::bb"));
        check("  over IPv4 on the next connection (Happy Eyeballs through Cloudflare): it goes on",
                s.checkExistingSession(code, "Firefox/140", "198.51.100.7"));
        check("another browser with the same cookie: refused", !s.checkExistingSession(code, "curl/8", "198.51.100.7"));
        check("an unknown session: refused", !s.checkExistingSession("nope", "Firefox/140", "198.51.100.7"));
    }
}
