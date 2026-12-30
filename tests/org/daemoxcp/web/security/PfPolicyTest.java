package org.daemoxcp.web.security;

import org.daemoxcp.web.system.Fail2ban;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.TreeSet;

/**
 * pf lets in only what is needed (PfPolicy).
 *
 *  1. the one-rule pf.conf Fail2ban wrote until 24/11/2026 (the anchor only, so pf let everything in) becomes the
 *     panel's: the anchor stays, and in come only SSH (sshd's ports and 22, without state), the web (443; 80 only while it sends http:// to https://), the
 *     panel's port, plus ICMP, ICMPv6 and DHCP replies; the metadata service is for root only, once;
 *  2. a pf.conf with rules the panel does not write is left alone, and so is one with another first line;
 *  3. a second time nothing changes; the MySQL port while MySQL is open to other machines, a second sshd port, a
 *     panel port equal to an sshd port are followed;
 *  4. the outputs it reads: sockstat (sshd's ports) and pfctl -sr (is a port let in), with the forms pfctl prints;
 *  5. the anchor Fail2ban looks for is the one in the file (two parts of the same thing, r26);
 *  6. on the VM, as root (-De2e.vm=yes): the real pfctl accepts the file it writes and prints the SSH rule without
 *     state (syntax only, nothing loaded), also with the panel's port only from Cloudflare;
 *  7. the panel's port only from Cloudflare (26/11/2026): the table from its file, the panel's port out of the others
 *     and into a rule of its own from the table, recognised and rewritten both ways, and read back from pfctl -sr.
 *
 * Usage:
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.security.PfPolicyTest
 *   on the VM, as root: java -De2e.vm=yes -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.security.PfPolicyTest
 */
public class PfPolicyTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    /** The one-rule /etc/pf.conf Fail2ban writes when the panel's policy could not be written. */
    static final String FAIL2BAN_FILE = """
            # Written by the panel to enforce fail2ban's blocks.
            # There is no blocking rule: pf without rules lets everything through,
            # so this file locks nobody out. The only rules that count are the ones
            # fail2ban puts in the anchor.
            anchor "f2b/*"
            """;

    /**
     * The VM's /etc/pf.conf on 24/11/2026, written by Fail2ban (build 121): the legacy format, kept word for word in
     * the Italian of that file, because PfPolicy still recognises it by its first line (LEGACY_FAIL2BAN_HEADER).
     */
    static final String LEGACY_FAIL2BAN_FILE = """
            # Scritto dal pannello per far valere i blocchi di fail2ban.
            # Non c'e' nessuna regola di blocco: pf senza regole lascia passare
            # tutto, quindi questo file non chiude fuori nessuno. Le uniche
            # regole che valgono sono quelle che fail2ban mette nell'anchor.
            anchor "f2b/*"
            """;

    static PfPolicy.Ports ports(List<Integer> ssh, List<Integer> services) {
        return new PfPolicy.Ports(new TreeSet<>(ssh), new TreeSet<>(services));
    }

    static long count(String text, String line) {
        return text.lines().filter(l -> l.trim().equals(line)).count();
    }

    public static void main(String[] args) throws Exception {
        PfPolicy.Ports p = ports(List.of(), List.of(2096));

        System.out.println("1. Fail2ban's one-rule file becomes the panel's");
        String next = PfPolicy.transform(FAIL2BAN_FILE, p);
        check("it is recognised", next != null);
        check("the same file as written until 25/11/2026, in Italian, is recognised too and gives the same result",
                next != null && next.equals(PfPolicy.transform(LEGACY_FAIL2BAN_FILE, p)));
        check("the first line is the panel's", next != null && next.startsWith(PfPolicy.HEADER + "\n"));
        check("fail2ban's anchor stays, once", next != null && count(next, Fail2ban.PF_ANCHOR) == 1);
        check("the anchor comes before the block", next != null && next.indexOf(Fail2ban.PF_ANCHOR) < next.indexOf("block in all"));
        check("incoming, everything else is dropped", next != null && count(next, "block in all") == 1);
        check("outgoing, everything passes", next != null && count(next, "pass out all keep state") == 1);
        check("SSH 22, from anywhere, an open session let go on", next != null && count(next, "pass in proto tcp to port { 22 } flags any keep state (max 1000, sloppy, tcp.opening 86400)") == 1);
        check("web and panel: 443, 2096; port 80 closed (nothing listens there unless it sends http:// to https://)",
                next != null && count(next, "pass in proto tcp to port { 443, 2096 } keep state") == 1);
        check("  with the redirect to https:// on, 80 too",
                count(PfPolicy.render(ports(List.of(), List.of(80, 2096))), "pass in proto tcp to port { 80, 443, 2096 } keep state") == 1);
        check("MySQL not let in while it is local", next != null && !next.contains("3306"));
        check("ICMP, ICMPv6, DHCP replies", next != null && next.contains("pass in inet proto icmp icmp-type { echoreq, unreach, timex, paramprob }\n")
                && count(next, "pass in inet6 proto icmp6") == 1 && count(next, "pass in inet proto udp from port 67 to port 68") == 1);
        check("the metadata service for root only, once", next != null && count(next, PfPolicy.METADATA_RULE) == 1);
        check("the loopback is not filtered", next != null && count(next, "set skip on lo") == 1);
        check("no Italian left in the new file", next != null && !next.contains("pannello") && !next.contains("regole"));

        System.out.println("2. files that are not the panel's stay as they are");
        check("someone else's first line", PfPolicy.transform("# my firewall\nanchor \"f2b/*\"\n", p) == null);
        check("Fail2ban's first line with a rule added by hand",
                PfPolicy.transform(FAIL2BAN_FILE + "pass in proto udp to port 53\n", p) == null);
        check("the panel's first line with a rule added by hand",
                PfPolicy.transform(next + "pass in proto tcp to port 8080\n", p) == null);
        // The comment line Fail2ban appends to a pf.conf that is not its own, word for word as it writes it
        check("Fail2ban's line added to someone else's file (anchor appended) is not the panel's",
                PfPolicy.transform("set skip on lo\npass\n\n# The fail2ban rules (jail x): added by the panel.\nanchor \"f2b/*\"\n", p) == null);
        check("no file", PfPolicy.transform(null, p) == null);

        System.out.println("3. the second time, and the ports that change");
        check("a second time nothing changes", next != null && next.equals(PfPolicy.transform(next, p)));
        check("the comments do not matter, only the rules", next != null
                && next.equals(PfPolicy.transform(next.replace("# The loopback is not filtered.", "# edited comment"), p)));
        String mysql = PfPolicy.transform(next, ports(List.of(), List.of(2096, 3306)));
        check("MySQL open to others: 3306 let in", mysql != null && count(mysql, "pass in proto tcp to port { 443, 2096, 3306 } keep state") == 1);
        check("and closed again", next.equals(PfPolicy.transform(mysql, p)));
        String ssh2 = PfPolicy.transform(next, ports(List.of(2222), List.of(2096)));
        check("a second sshd port: 22 and 2222", ssh2 != null && count(ssh2, "pass in proto tcp to port { 22, 2222 } flags any keep state (max 1000, sloppy, tcp.opening 86400)") == 1);
        PfPolicy.Ports same = ports(List.of(2096), List.of(2096));
        check("a panel port equal to an sshd port stays in the SSH rule only", !same.services().contains(2096) && same.ssh().contains(2096));

        System.out.println("4. what it reads");
        String sockstat = """
                USER     COMMAND    PID   FD  PROTO  LOCAL ADDRESS         FOREIGN ADDRESS
                root     sshd       33220 7   tcp4   *:22                  *:*
                root     sshd       33220 8   tcp6   *:2222                *:*
                root     java       24389 14  tcp46  *:2096                *:*
                mysql    mysqld     67954 22  tcp4   127.0.0.1:3306        *:*
                """;
        check("sshd's ports from sockstat", PfPolicy.sshPorts(sockstat).equals(new TreeSet<>(List.of(22, 2222))));
        check("nothing from an empty output", PfPolicy.sshPorts("").isEmpty() && PfPolicy.sshPorts(null).isEmpty());
        // pfctl -sr on the VM, 24/11/2026, after pfctl -nvf of this class's rules: names from /etc/services.
        String rules = """
                block drop in all
                pass out all flags S/SA keep state
                pass in proto tcp from any to any port = ssh no state
                pass in proto tcp from any to any port = 2222 no state
                pass in proto tcp from any to any port = http flags S/SA keep state
                pass in proto tcp from any to any port = https flags S/SA keep state
                pass in proto tcp from any to any port = 2096 flags S/SA keep state
                pass in proto tcp from any to any port = mysql flags S/SA keep state
                """;
        String services = """
                ssh		 22/tcp	   #Secure Shell Login
                ssh		 22/udp	   #Secure Shell Login
                http		 80/tcp	   www www-http	#World Wide Web HTTP
                https		443/tcp
                mysql		3306/tcp   #MySQL
                # 2096/tcp is not here
                """;
        check("names from /etc/services, aliases included", PfPolicy.namesIn(services, 80).equals(new java.util.LinkedHashSet<>(List.of("http", "www", "www-http")))
                && PfPolicy.namesIn(services, 3306).equals(java.util.Set.of("mysql")));
        check("a port without a name has none, a comment is not a name", PfPolicy.namesIn(services, 2096).isEmpty());
        check("SSH by name", PfPolicy.letsIn(rules, 22, PfPolicy.namesIn(services, 22)));
        check("80 and 443 by name", PfPolicy.letsIn(rules, 80, PfPolicy.namesIn(services, 80)) && PfPolicy.letsIn(rules, 443, PfPolicy.namesIn(services, 443)));
        check("MySQL by name", PfPolicy.letsIn(rules, 3306, PfPolicy.namesIn(services, 3306)));
        check("the panel and a second sshd port by number", PfPolicy.letsIn(rules, 2096, java.util.Set.of()) && PfPolicy.letsIn(rules, 2222, java.util.Set.of()));
        check("without the names, ssh is not 22: the names are needed", !PfPolicy.letsIn(rules, 22, java.util.Set.of()));
        check("a port that is not there", !PfPolicy.letsIn(rules, 8080, java.util.Set.of()));
        check("a port in a list", PfPolicy.letsIn("pass in proto tcp from any to any port { 22 2222 } keep state", 2222, java.util.Set.of()));
        check("a block rule does not let in", !PfPolicy.letsIn("block drop in proto tcp from any to any port = 2096", 2096, java.util.Set.of()));
        check("a udp rule does not let a tcp port in", !PfPolicy.letsIn("pass in proto udp from any to any port = 2096 keep state", 2096, java.util.Set.of()));
        check("2096 is not 20960", !PfPolicy.letsIn("pass in proto tcp from any to any port = 20960 keep state", 2096, java.util.Set.of()));

        System.out.println("5. Fail2ban finds its anchor in the file");
        check("Fail2ban.hasAnchor sees it", next != null && Fail2ban.hasAnchor(next));

        System.out.println("7. the panel's port only from Cloudflare");
        String cf = PfPolicy.render(p, 2096);
        String tableLine = "table <cloudflare> persist file \"" + org.daemoxcp.web.system.CloudflareRanges.TABLE_FILE + "\"";
        check("the table, from the file the panel keeps up to date", count(cf, tableLine) == 1);
        check("the table before every rule that uses it", cf.indexOf(tableLine) < cf.indexOf("<cloudflare> to port"));
        check("the panel's port in a rule of its own, from the table",
                count(cf, "pass in proto tcp from <cloudflare> to port { 2096 } keep state") == 1);
        check("and out of the ports open to everyone: 443 only", count(cf, "pass in proto tcp to port { 443 } keep state") == 1);
        check("SSH as it was", count(cf, "pass in proto tcp to port { 22 } flags any keep state (max 1000, sloppy, tcp.opening 86400)") == 1);
        String stateless = cf.replace("pass in proto tcp to port { 22 } flags any keep state (max 1000, sloppy, tcp.opening 86400)\n", "").replace("port { 22 } flags S/SA keep state", "port { 22 } flags any no state");
        check("  its rule until 1.0.6, with which a ban that closes SSH too cut an open session, is rewritten at the next start",
                !stateless.equals(cf) && cf.equals(PfPolicy.transform(stateless, p, 2096)));
        check("  one that begins after pf has the last rule, with the usual times", cf.contains(" tcp.opening 86400)\npass in proto tcp to port { 22 } flags S/SA keep state\n"));
        check("the way back is written in the file", cf.contains("--panel-port everyone"));
        check("its own file is recognised: a second time nothing changes", cf.equals(PfPolicy.transform(cf, p, 2096)));
        check("and turned back to every address when the setting says so", next.equals(PfPolicy.transform(cf, p, -1)));
        check("from the one-rule file of before, straight to Cloudflare only", cf.equals(PfPolicy.transform(FAIL2BAN_FILE, p, 2096)));
        check("someone else's table is not the panel's: left alone",
                PfPolicy.transform(next + "table <mine> persist file \"/etc/mine\"\n", p, 2096) == null);
        check("with MySQL open to others, 3306 stays open to everyone and only the panel is Cloudflare's",
                count(PfPolicy.render(ports(List.of(), List.of(2096, 3306)), 2096), "pass in proto tcp to port { 443, 3306 } keep state") == 1);
        check("pfctl -sr prints the rule with the table: letsIn sees the panel's port",
                PfPolicy.letsIn("pass in proto tcp from <cloudflare> to any port = 2096 flags S/SA keep state", 2096, java.util.Set.of()));

        System.out.println("5b. the sites' users (28/11/2026, group C)");
        PfPolicy.Ports withSites = new PfPolicy.Ports(new java.util.TreeSet<>(List.of(22)), new java.util.TreeSet<>(List.of(2096)),
                new PfPolicy.SiteRules(new java.util.TreeSet<>(List.of(1002, 1005)), 2096));
        String sites = PfPolicy.render(withSites, 2096);
        check("no site user: the loopback not filtered, as before", PfPolicy.render(ports(List.of(), List.of(2096)), 2096).contains("set skip on lo\n")
                && !PfPolicy.render(ports(List.of(), List.of(2096)), 2096).contains("lo0"));
        check("with sites: the panel's port, Kafka and Connect closed to their users on this machine",
                sites.contains("block return out quick proto { tcp, udp } to (self) port { 2096, 8083, 9092, 9093 } user { 1002, 1005 }\n"));
        check("  this machine's addresses followed as they change: (self), never the bare self read once", !sites.contains(" to self ")
                && !sites.contains("! self"));
        check("  port 25 closed to them whatever the address (465 and 587 stay)", sites.contains("block return out quick proto tcp to port 25 user { 1002, 1005 }\n"));
        check("  the rest of the loopback passes, quick, before the blocks of the rest", sites.contains("pass quick on lo0 all no state\n")
                && sites.indexOf("pass quick on lo0 all") < sites.indexOf("block in all") && !sites.contains("set skip on lo"));
        check("  the blocks for the sites come before the loopback's pass", sites.indexOf("to (self) port") > 0 && sites.indexOf("to (self) port") < sites.indexOf("pass quick on lo0 all")
                && sites.indexOf("to port 25 user") < sites.indexOf("pass quick on lo0 all"));
        String until106 = sites.replace("pass quick on lo0 all no state\n", "pass quick on lo0 all\n");
        check("  its rule until 1.0.6, with which what was open on this machine stayed mute at the first site, is rewritten at the next start",
                !until106.equals(sites) && sites.equals(PfPolicy.transform(until106, withSites, 2096)));
        check("the panel recognises its file with these rules (transform rewrites it, does not leave it)",
                PfPolicy.transform(sites, withSites, 2096) != null && PfPolicy.transform(sites, withSites, 2096).equals(sites));
        check("  a site user more: the list follows", PfPolicy.transform(sites, new PfPolicy.Ports(new java.util.TreeSet<>(List.of(22)),
                new java.util.TreeSet<>(List.of(2096)), new PfPolicy.SiteRules(new java.util.TreeSet<>(List.of(1002, 1005, 1007)), 2096)), 2096)
                .contains("user { 1002, 1005, 1007 }"));

        System.out.println("5c. MySQL only from the MySQL page's list (29/11/2026, M6)");
        PfPolicy.Ports withMysql = new PfPolicy.Ports(new java.util.TreeSet<>(List.of(22)), new java.util.TreeSet<>(List.of(2096)),
                PfPolicy.SiteRules.NONE, 3306);
        String my = PfPolicy.render(withMysql, 2096);
        check("the table declared from MysqlClients' file", my.contains("table <mysql_clients> persist file \""
                + org.daemoxcp.web.system.MysqlClients.tableFile + "\"\n"));
        check("  MySQL's port only from the table", my.contains("pass in proto tcp from <mysql_clients> to port 3306 keep state\n"));
        // (the panel's port here only from Cloudflare: so the ports open to every address are 443 alone)
        check("  and never in the ports open to every address", !my.contains("3306 }") && my.contains("pass in proto tcp to port { 443 } keep state\n"));
        String myV4 = PfPolicy.render(withMysql, 2096, "inet ");
        check("with IPv4 only (Settings): the table's rule takes the family, and IPv6 to 3306 is refused at once",
                myV4.contains("pass in inet proto tcp from <mysql_clients> to port 3306 keep state\n")
                && myV4.contains("block return in inet6 proto tcp to port { 443, 2096, 3306 }\n"));
        String noMysql = PfPolicy.render(new PfPolicy.Ports(new java.util.TreeSet<>(List.of(22)), new java.util.TreeSet<>(List.of(2096))), 2096);
        check("switch off: no table, no rule, no 3306", !noMysql.contains("mysql_clients") && !noMysql.contains("3306"));
        check("the panel recognises its file with the table (transform rewrites it, does not leave it)",
                PfPolicy.transform(my, withMysql, 2096) != null && PfPolicy.transform(my, withMysql, 2096).equals(my)
                && PfPolicy.transform(myV4, withMysql, 2096, "inet ").equals(myV4));
        PfPolicy.Ports read = PfPolicy.portsFor(new java.util.TreeSet<>(List.of(22)), 2096, 3306, false, new java.util.TreeSet<>());
        check("what is read: MySQL's port never among those open to every address, only in its own rule",
                read.mysql() == 3306 && !read.services().contains(3306) && read.services().equals(new java.util.TreeSet<>(List.of(443, 2096))));
        check("  the switch off: no MySQL at all; 80 only with its redirect", PfPolicy.portsFor(new java.util.TreeSet<>(List.of(22)), 2096, -1, true,
                new java.util.TreeSet<>()).mysql() == -1 && PfPolicy.portsFor(new java.util.TreeSet<>(List.of(22)), 2096, -1, true, new java.util.TreeSet<>()).services().contains(80));
        // The pf.conf written until 29/11/2026, MySQL's port open to every address: the next start moves it behind the table.
        String old = PfPolicy.render(ports(List.of(22), List.of(2096, 3306)), 2096);
        String moved = PfPolicy.transform(old, withMysql, 2096);
        check("the old file (3306 open to everyone) is the panel's, and becomes 3306 from the list only",
                old.contains("pass in proto tcp to port { 443, 3306 } keep state\n") && moved != null && moved.equals(my));

        if ("yes".equals(System.getProperty("e2e.vm"))) {
            System.out.println("6. the real pfctl (syntax only)");
            Path fs = Files.createTempFile("pfpolicy-sites", ".conf");
            // Cloudflare's table from a file of the test's: the panel writes the real one only once its name goes through
            // Cloudflare (a clean install on the VM has none, and pfctl would not load the rules).
            Path sitesTable = Files.createTempFile("cloudflare", ".list");
            java.util.List<String> cfRanges = new java.util.ArrayList<>(org.daemoxcp.web.system.TrustedProxy.builtInV4());
            cfRanges.addAll(org.daemoxcp.web.system.TrustedProxy.builtInV6());
            Files.writeString(sitesTable, "# test\n" + String.join("\n", cfRanges) + "\n");
            String realTable = "\"" + org.daemoxcp.web.system.CloudflareRanges.TABLE_FILE + "\"";
            check("the sites' rules name the panel's table file", sites.contains(realTable));
            Files.writeString(fs, sites.replace(realTable, "\"" + sitesTable + "\""));
            Process ps = new ProcessBuilder("/sbin/pfctl", "-nvf", fs.toString()).redirectErrorStream(true).start();
            String outs = new String(ps.getInputStream().readAllBytes());
            int rcs = ps.waitFor();
            check("pfctl -nf accepts the sites' rules", rcs == 0);
            check("  it prints them with the users", outs.contains("user = 1002") && (outs.contains("port = smtp") || outs.contains("port = 25")));
            check("  (self) kept as it is, followed as the addresses change, not turned into today's addresses", outs.contains("to (self) port = 2096 user = 1002")
                    && outs.contains("to any port = smtp user = 1002"));
            if (rcs != 0) System.out.println(outs);
            Files.deleteIfExists(fs);
            Files.deleteIfExists(sitesTable);
            Path f = Files.createTempFile("pfpolicy", ".conf");
            // With the redirect to https:// on (80 let in), to read 80 by its name too.
            Files.writeString(f, PfPolicy.render(ports(List.of(2222), List.of(80, 2096, 3306))));
            Process pr = new ProcessBuilder("/sbin/pfctl", "-nvf", f.toString()).redirectErrorStream(true).start();
            String out = new String(pr.getInputStream().readAllBytes());
            int rc = pr.waitFor();
            check("pfctl -nf accepts the file", rc == 0);
            check("the SSH rule takes a session opened before pf was turned on too", out.contains("port = ssh flags any keep state (") && out.contains("port = 2222 flags any keep state (")
                    && out.contains("sloppy"));
            check("the services keep state", out.contains("port = 2096 flags S/SA keep state") && out.contains("port = mysql flags S/SA keep state"));
            check("and letsIn reads that output with this machine's /etc/services",
                    PfPolicy.letsIn(out, 22) && PfPolicy.letsIn(out, 2222) && PfPolicy.letsIn(out, 2096) && PfPolicy.letsIn(out, 3306)
                    && PfPolicy.letsIn(out, 80) && PfPolicy.letsIn(out, 443) && !PfPolicy.letsIn(out, 8080));
            if (rc != 0) System.out.println(out);

            // With the panel's port only from Cloudflare: the table file next to it, with the ranges in the code.
            Path table = Files.createTempFile("cloudflare", ".list");
            Path saved = org.daemoxcp.web.system.CloudflareRanges.TABLE_FILE;
            org.daemoxcp.web.system.CloudflareRanges.TABLE_FILE = table;
            try {
                java.util.List<String> all = new java.util.ArrayList<>(org.daemoxcp.web.system.TrustedProxy.builtInV4());
                all.addAll(org.daemoxcp.web.system.TrustedProxy.builtInV6());
                Files.writeString(table, "# test\n" + String.join("\n", all) + "\n");
                Files.writeString(f, PfPolicy.render(ports(List.of(2222), List.of(2096, 3306)), 2096));
                pr = new ProcessBuilder("/sbin/pfctl", "-nvf", f.toString()).redirectErrorStream(true).start();
                out = new String(pr.getInputStream().readAllBytes());
                rc = pr.waitFor();
                check("pfctl -nf accepts the file with the table", rc == 0);
                check("it prints the panel's rule from the table, and letsIn sees it",
                        out.contains("from <cloudflare> to any port = 2096") && PfPolicy.letsIn(out, 2096));
                check("the table is declared from the file (pfctl -n does not load it, so its " + all.size() + " ranges are counted on the real pf)",
                        out.contains("table <cloudflare> persist file"));
                if (rc != 0) System.out.println(out);
            } finally {
                org.daemoxcp.web.system.CloudflareRanges.TABLE_FILE = saved;
                Files.deleteIfExists(table);
                Files.deleteIfExists(f);
            }

            // MySQL's table from its file, with an IPv4 and an IPv6 network in it.
            Path myTable = Files.createTempFile("mysql-clients", ".list");
            Path savedMy = org.daemoxcp.web.system.MysqlClients.tableFile;
            org.daemoxcp.web.system.MysqlClients.tableFile = myTable;
            // The panel's rule draws Cloudflare's table too: from a file of the test's, as above.
            Path cfTable = Files.createTempFile("cloudflare", ".list");
            Path savedCf = org.daemoxcp.web.system.CloudflareRanges.TABLE_FILE;
            org.daemoxcp.web.system.CloudflareRanges.TABLE_FILE = cfTable;
            try {
                Files.writeString(cfTable, "# test\n" + String.join("\n", cfRanges) + "\n");
                Files.writeString(myTable, "# test\n203.0.113.0/24\n2001:db8::/48\n");
                Path g = Files.createTempFile("pfpolicy-mysql", ".conf");
                Files.writeString(g, PfPolicy.render(new PfPolicy.Ports(new java.util.TreeSet<>(List.of(22)), new java.util.TreeSet<>(List.of(2096)),
                        PfPolicy.SiteRules.NONE, 3306), 2096, "inet "));
                Process pm = new ProcessBuilder("/sbin/pfctl", "-nvf", g.toString()).redirectErrorStream(true).start();
                String outm = new String(pm.getInputStream().readAllBytes());
                int rcm = pm.waitFor();
                check("pfctl -nf accepts MySQL's table and its rule", rcm == 0);
                check("  it prints 3306 from <mysql_clients> only, never open to every address",
                        outm.contains("table <mysql_clients> persist file") && outm.contains("from <mysql_clients> to any port = mysql")
                        && !java.util.Arrays.stream(outm.split("\n")).anyMatch(l -> l.startsWith("pass in") && l.contains("port = mysql") && !l.contains("<mysql_clients>")));
                if (rcm != 0) System.out.println(outm);
                Files.deleteIfExists(g);
            } finally {
                org.daemoxcp.web.system.MysqlClients.tableFile = savedMy;
                org.daemoxcp.web.system.CloudflareRanges.TABLE_FILE = savedCf;
                Files.deleteIfExists(myTable);
                Files.deleteIfExists(cfTable);
            }
        }

        System.out.println("6b. the sites' FTP server, only from its users' addresses (FtpUsers, FtpServer)");
        String command = "from <ftp_clients> to port 21 keep state\n", files = "from <ftp_clients> to port 2100:2199 user { 20001, 20002 } keep state\n";
        PfPolicy.Ports ftpOn = ports(List.of(22), List.of(2096)).withFtp(new PfPolicy.Ftp(new TreeSet<>(List.of(20002, 20001))));
        String ftp = PfPolicy.render(ftpOn, 2096);
        check("the table declared from FtpUsers' file", ftp.contains("table <ftp_clients> persist file \"" + org.daemoxcp.web.system.FtpUsers.tableFile + "\"\n"));
        check("  its ports only from the table", ftp.contains("pass in proto tcp " + command)
                && ftp.contains("pass in proto tcp to port { 443 } keep state\n"));
        check("  the files' ports only where a site's user that has FTP listens, and that is the only rule for them",
                ftp.contains("pass in proto tcp " + files) && ftp.lines().filter(l -> l.contains("2100")).count() == 1);
        check("  the log says the ranges beside Cloudflare's addresses, not after the FTP server's", PfPolicy.withLimits(ftpOn, 2096, 22)
                .equals(", and the panel's port 2096 only from Cloudflare's addresses [22 ranges], the sites' FTP server 21 and 2100:2199 from its users' addresses")
                && PfPolicy.withLimits(ports(List.of(22), List.of(2096)), 2096, -1).equals(", and the panel's port 2096 only from Cloudflare's addresses")
                && PfPolicy.withLimits(ports(List.of(22), List.of(2096)), 0, -1).isEmpty());
        check("the terminal menu's list: SSH, the sites, the panel, and what is open to some addresses only", PfPolicy.portsLetIn(ports(List.of(22), List.of(2096))).equals("22, 443, 2096")
                && PfPolicy.portsLetIn(PfPolicy.portsFor(new TreeSet<>(List.of(22, 2222)), 2096, 3306, true, new TreeSet<>()).withFtp(ftpOn.ftp())).equals("21, 22, 80, 443, 2096, 2222, 3306, 2100-2199"));
        String nobody = PfPolicy.render(ports(List.of(22), List.of(2096)).withFtp(new PfPolicy.Ftp(new TreeSet<>())), 2096);
        check("  with nobody who may enter: the first port alone", nobody.contains(command) && !nobody.contains("2100") && ftp.equals(PfPolicy.transform(nobody, ftpOn, 2096)));
        PfPolicy.Ports twoSites = new PfPolicy.Ports(new TreeSet<>(List.of(22)), new TreeSet<>(List.of(2096)), new PfPolicy.SiteRules(new TreeSet<>(List.of(20001, 20002)), 2096), -1);
        String own = "block return out quick proto { tcp, udp } to (self) port ";
        check("  the sites' programs do not reach it from this machine: they would take the places of who comes from outside",
                PfPolicy.render(twoSites.withFtp(ftpOn.ftp()), 2096).contains(own + "{ 21, 2096, 8083, 9092, 9093 } user { 20001, 20002 }\n")
                        && PfPolicy.render(twoSites, 2096).contains(own + "{ 2096, 8083, 9092, 9093 } user { 20001, 20002 }\n"));
        String ftpV4 = PfPolicy.render(ftpOn, 2096, "inet ");
        check("with IPv4 only (Settings): the rule takes the family, and IPv6 to 21 is refused at once",
                ftpV4.contains("pass in inet proto tcp " + command) && ftpV4.contains("pass in inet proto tcp " + files)
                        && ftpV4.contains("block return in inet6 proto tcp to port { 21, 443, 2096 }\n"));
        String noFtp = PfPolicy.render(ports(List.of(22), List.of(2096)), 2096);
        check("turned off: no table, no rule, and the file is the one of before the FTP server", !noFtp.contains("ftp_clients") && !noFtp.contains("2100"));
        check("  turned on and off, the panel's file each time", ftp.equals(PfPolicy.transform(noFtp, ftpOn, 2096))
                && noFtp.equals(PfPolicy.transform(ftp, ports(List.of(22), List.of(2096)), 2096))
                && noFtp.equals(PfPolicy.transform(ftpV4, ports(List.of(22), List.of(2096)), 2096)));
        check("the SSH rule is the same with it", ftp.lines().filter(l -> l.contains("port 22") || l.contains("{ 22")).toList()
                .equals(noFtp.lines().filter(l -> l.contains("port 22") || l.contains("{ 22")).toList()));
        if ("yes".equals(System.getProperty("e2e.vm"))) {
            Path table = Files.createTempFile("pfpolicy-ftp", ".txt"), ff = Files.createTempFile("pfpolicy-ftp", ".conf");
            Files.writeString(table, "198.51.100.9\n2001:db8:1::/64\n");
            Files.writeString(ff, ftp.replace(org.daemoxcp.web.system.FtpUsers.tableFile.toString(), table.toString())
                    .lines().filter(l -> !l.contains("cloudflare")).collect(java.util.stream.Collectors.joining("\n", "", "\n")));
            Process pf = new ProcessBuilder("/sbin/pfctl", "-nvf", ff.toString()).redirectErrorStream(true).start();
            String outf = new String(pf.getInputStream().readAllBytes());
            int rcf = pf.waitFor();
            check("pfctl -nf accepts the FTP server's rules", rcf == 0);
            check("  it prints 21 and the range from <ftp_clients> only", outf.lines().anyMatch(l -> l.startsWith("pass in") && l.contains("<ftp_clients>") && l.contains("port = ftp"))
                    && outf.lines().anyMatch(l -> l.startsWith("pass in") && l.contains("<ftp_clients>") && l.contains("2100:2199") && l.contains("user = 20001")));
            if (rcf != 0) System.out.println(outf);
            Files.deleteIfExists(table);
            Files.deleteIfExists(ff);
        }

        System.out.println("7. Kafka's ports reach only Kafka's user (security review 01/12/2026, F27, F40, F45, F86)");
        String kafkaRule = "block return in quick proto tcp to port { 8083, 9092, 9093 } user != 783";
        PfPolicy.Ports kafkaOnly = new PfPolicy.Ports(new TreeSet<>(List.of(22)), new TreeSet<>(List.of(2096)),
                new PfPolicy.SiteRules(new TreeSet<>(), 2096, 783), -1);
        String k = PfPolicy.render(kafkaOnly, 2096);
        check("with Kafka's user and no site: the rule, once, and the loopback filtered (no \"set skip on lo\")",
                count(k, kafkaRule) == 1 && count(k, "set skip on lo") == 0 && count(k, PfPolicy.LOOPBACK) == 1);
        check("  before the loopback's pass (quick: the first that matches decides)", k.indexOf(kafkaRule) < k.indexOf(PfPolicy.LOOPBACK + "\n"));
        check("  the file is the panel's again at the next start", k.equals(PfPolicy.transform(k, kafkaOnly, 2096)));
        PfPolicy.Ports both = new PfPolicy.Ports(new TreeSet<>(List.of(22)), new TreeSet<>(List.of(2096)),
                new PfPolicy.SiteRules(new TreeSet<>(List.of(1002, 1003)), 2096, 783), -1);
        String kb = PfPolicy.render(both, 2096);
        check("with sites too: the sites' rules and Kafka's, each once, before the loopback's pass",
                count(kb, kafkaRule) == 1 && count(kb, PfPolicy.SITES_LOCAL + "{ 2096, 8083, 9092, 9093 } user { 1002, 1003 }") == 1
                        && kb.indexOf(kafkaRule) < kb.indexOf(PfPolicy.LOOPBACK + "\n") && kb.equals(PfPolicy.transform(kb, both, 2096)));
        PfPolicy.Ports noKafka = new PfPolicy.Ports(new TreeSet<>(List.of(22)), new TreeSet<>(List.of(2096)), PfPolicy.SiteRules.NONE, -1);
        check("without Kafka: no rule, the loopback as before", !PfPolicy.render(noKafka, 2096).contains("user != 783")
                && count(PfPolicy.render(noKafka, 2096), "set skip on lo") == 1);
        check("a file written before (no Kafka rule) becomes the one with it",
                k.equals(PfPolicy.transform(PfPolicy.render(noKafka, 2096), kafkaOnly, 2096)));
        check("Kafka removed: back to the loopback not filtered", PfPolicy.render(noKafka, 2096).equals(PfPolicy.transform(k, noKafka, 2096)));
        Path savedPasswd = PfPolicy.passwd;
        Path pw = Files.createTempFile("passwd", "");
        try {
            PfPolicy.passwd = pw;
            Files.writeString(pw, "root:*:0:0:Charlie &:/root:/bin/sh\nkafkaish:*:900:900::/:/usr/sbin/nologin\nkafka:*:783:783:Kafka:/usr/local/kafka:/usr/sbin/nologin\n");
            check("Kafka's uid from /etc/passwd: 783, not a user whose name starts the same", PfPolicy.kafkaUid() == 783);
            Files.writeString(pw, "root:*:0:0:Charlie &:/root:/bin/sh\n");
            check("  no kafka user: -1", PfPolicy.kafkaUid() == -1);
            Files.writeString(pw, "kafka:*:x:783::/:/usr/sbin/nologin\n");
            check("  a uid that is not a number: -1", PfPolicy.kafkaUid() == -1);
        } finally {
            PfPolicy.passwd = savedPasswd;
            Files.deleteIfExists(pw);
        }
        check("the ports portsFor reads with Kafka's uid", PfPolicy.portsFor(new TreeSet<>(List.of(22)), 2096, -1, false, new TreeSet<>(), 783).sites().kafkaUid() == 783
                && PfPolicy.portsFor(new TreeSet<>(List.of(22)), 2096, -1, false, new TreeSet<>()).sites().kafkaUid() == -1);
        String pfSource = Files.readString(Path.of("src/main/java/org/daemoxcp/web/security/PfPolicy.java"));
        int cp = pfSource.indexOf("static Ports currentPorts()");
        check("  the panel's own ports (currentPorts) are read with Kafka's uid",
                cp > 0 && pfSource.indexOf("sites, kafkaUid())", cp) > cp && pfSource.indexOf("sites, kafkaUid())", cp) < pfSource.indexOf("static int kafkaUid()"));
        // /etc/passwd not read (MAIL-PARITY.md stage 6): until 18/12/2026 that was no site user, and pf.conf was written
        // again without the sites' rules. Now no ports at all, and ensure() leaves pf as it is.
        java.lang.reflect.Field sitePasswd = org.daemoxcp.web.system.SiteUser.class.getDeclaredField("passwd");
        sitePasswd.setAccessible(true);
        Object keepSitePasswd = sitePasswd.get(null);
        Path unreadable = Files.createTempDirectory("pfpolicy-passwd");
        try {
            sitePasswd.set(null, unreadable);
            check("/etc/passwd not read: the sites' users not known (null), never none; no ports, so pf.conf is not written",
                    PfPolicy.siteUids() == null && PfPolicy.currentPorts() == null);
        } finally {
            sitePasswd.set(null, keepSitePasswd);
            Files.deleteIfExists(unreadable);
        }
        int en = pfSource.indexOf("public static synchronized void ensure(boolean asked)");
        check("  ensure() stops before anything when the ports are not known", en > 0 && pfSource.indexOf("if (ports == null) {", en) > en
                && pfSource.indexOf("if (ports == null) {", en) < pfSource.indexOf("if (!Files.isRegularFile(pfConf)) {", en));
        if ("yes".equals(System.getProperty("e2e.vm"))) {
            Path kf = Files.createTempFile("pfpolicy-kafka", ".conf");
            Files.writeString(kf, PfPolicy.render(both));
            Process pk = new ProcessBuilder("/sbin/pfctl", "-nvf", kf.toString()).redirectErrorStream(true).start();
            String outk = new String(pk.getInputStream().readAllBytes());
            int rck = pk.waitFor();
            check("pfctl -nf accepts Kafka's rule", rck == 0);
            check("  it prints it with the user: " + outk.lines().filter(l -> l.contains("user != 783")).findFirst().orElse("(none)"),
                    outk.lines().anyMatch(l -> l.startsWith("block return in quick proto tcp from any to any port = 8083 user != 783")));
            if (rck != 0) System.out.println(outk);
            Files.deleteIfExists(kf);
        }

        System.out.println(failed == 0 ? "ALL OK" : "FAILED: " + failed);
        System.exit(failed == 0 ? 0 : 1);
    }
}
