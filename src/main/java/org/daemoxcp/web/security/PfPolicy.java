package org.daemoxcp.web.security;

import org.daemoxcp.web.system.Fail2ban;
import org.daemoxcp.web.system.MysqlListen;
import org.daemoxcp.web.system.Product;
import org.daemoxcp.web.util.Shell;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * pf lets in only what is needed. Ported from DaemoxCP Mail (security.PfPolicy), where the owner decided it on
 * 2026-11-08.
 *
 * <p>Measured on the VM on 2026-11-24, after an install from the README: pf was on with a pf.conf of one rule, the
 * fail2ban anchor. pf without a pass or block rule lets everything in, so every listening port was reachable from
 * anyone: MySQL (3306, and 33060 of the X protocol), ntpd as a server (123/udp), syslogd (514/udp).
 *
 * <p>Now only this list gets in, the rest is dropped; outgoing, everything passes but port 25 for the sites' users and
 * the provider's metadata service (below):
 * <ul>
 *   <li>SSH: the ports sshd listens on now, and 22 in any case, open to everyone exactly as before. SSH is not
 *       touched: its rule is stateless, as SSH was before pf had rules, so a session already open when this file
 *       is loaded goes on (a "keep state" rule makes state only from a new connection's first packet, and the
 *       session's next packet would be dropped);</li>
 *   <li>the web: 443, and 80 only while the Settings page's "port 80 to https://" switch is on (HttpRedirect);</li>
 *   <li>the panel, on its port;</li>
 *   <li>MySQL, on its port, only while the "Remote connections" switch of the MySQL page is on, and only from the
 *       addresses of that page's list, pf's table &lt;mysql_clients&gt; (MysqlClients, 29/11/2026: until then from
 *       every address of the internet); with the list empty, from nobody;</li>
 *   <li>the sites' FTP server, on its ports, only while the FTP users page has it on, and only from the addresses of its
 *       users, pf's table &lt;ftp_clients&gt; (FtpUsers): every address when one of them has none written;</li>
 *   <li>what the machine loses the network without: essential ICMP, ICMPv6 (IPv6 neighbours and routers), the
 *       DHCP and DHCPv6 replies.</li>
 * </ul>
 * The provider's metadata service (169.254.169.254, and fd00:ec2::254 over IPv6) is for root only: it holds the configuration the server was
 * created with, and on a web host the sites' code runs on the machine.
 *
 * <p>Only a pf.conf of the panel is rewritten: this class's (its first line), or the one-rule file Fail2ban wrote
 * until 2026-11-24. One with anyone else's rules stays as it is, and the log says so. No pf.conf at all and pf off:
 * the panel writes this one and turns pf on. A pf.conf of the panel with pf off: someone turned it off, the file is
 * kept current and pf stays off. Before loading: a copy and the syntax test; after: the rules in the kernel are
 * checked, and if SSH or the panel do not turn out open it goes back to how it was.
 *
 * <p>The panel's port only from Cloudflare (26/11/2026, the owner's decision): when the panel's name goes through
 * Cloudflare's proxy (it resolves only to Cloudflare's addresses), pf lets the panel's port in only from Cloudflare's
 * addresses, the table {@code <cloudflare>} that {@link org.daemoxcp.web.system.CloudflareRanges} keeps up to date.
 * Then whoever knows the server's address cannot reach the panel straight, skipping Cloudflare and its rules. Where
 * the name does not go through Cloudflare nothing changes, so no panel is shut out of reach. The setting
 * {@link #PANEL_FROM} turns it off ("everyone"), from the Settings page or from the server's terminal, as root, in
 * the panel's folder: {@code java -jar daemoxcp-web.jar --panel-port everyone} (and {@code cloudflare} to turn it on).
 */
public final class PfPolicy {

    private static final Logger LOGGER = Logger.getLogger(PfPolicy.class.getName());

    static Path pfConf = Path.of("/etc/pf.conf");
    static final String PFCTL = "/sbin/pfctl";
    /** The copies of the pf.conf files this class replaced. */
    static final Path BACKUPS = Path.of("/var/db/" + Product.SLUG + "/config-backups");

    /** The first line of the pf.conf written from here. */
    static final String HEADER = "# /etc/pf.conf, written by " + Product.NAME + ": only what is needed gets in.";
    /**
     * The first line of the one-rule pf.conf Fail2ban writes when the panel's policy could not be written (only the
     * anchor, nothing blocked): until 2026-11-24 the only pf.conf the panel wrote.
     */
    public static final String FAIL2BAN_HEADER = "# Written by the panel to enforce fail2ban's blocks.";
    /** The same first line as it was written until 25/11/2026, in Italian (r26): that pf.conf is still the panel's. */
    static final String LEGACY_FAIL2BAN_HEADER = "# Scritto dal pannello per far valere i blocchi di fail2ban.";

    /** The rules of a pf.conf of the panel that are not the policy: they stay. */
    private static final List<String> PANEL_RULES = List.of("set skip on lo", Fail2ban.PF_ANCHOR);

    /**
     * The provider's metadata service for root only (the same rule as DaemoxCP Mail, measured there on Hetzner), at
     * its IPv4 address and at the IPv6 one some providers use (AWS: fd00:ec2::254), since 26/11/2026.
     */
    static final String METADATA_RULE = "block return out quick proto { tcp, udp } to { 169.254.169.254, fd00:ec2::254 } user != 0";
    /** The same rule until 26/11/2026, IPv4 only: recognised as the panel's, and rewritten. */
    static final String METADATA_RULE_IPV4 = "block return out quick proto { tcp, udp } to 169.254.169.254 user != 0";
    /** The DHCPv6 replies (server port 547 to client port 546), for a provider that gives IPv6 that way. */
    static final String DHCPV6_RULE = "pass in inet6 proto udp from port 547 to port 546";

    /** pf's table of Cloudflare's addresses, and the rule of the panel's port that uses it. */
    static final String TABLE = "<" + org.daemoxcp.web.system.CloudflareRanges.PF_TABLE + ">";
    static final String FROM_CLOUDFLARE_RULE = "pass in proto tcp from " + TABLE + " to port ";
    /** The same rule's text after the family, if any ("pass in inet6 proto tcp from <...> to port "): how it is recognised. */
    static final String FROM_CLOUDFLARE_CORE = "proto tcp from " + TABLE + " to port ";

    /**
     * The two rules for the sites' users, and the loopback's pass that replaces "set skip on lo".
     *
     * <p>"(self)", in parentheses: pf follows this machine's addresses as they come and go. A bare "self" is turned
     * into the addresses there are when pf loads its rules (pf.conf(5)), so an address that comes later (a DHCP
     * reply after pf started, an alias) was not in it: measured on the VM, a site's PHP reached the panel's port at
     * an alias added to lo0 after pf loaded. Port 25 is closed whatever the address: there is no mail server on the
     * machine, and "to ! self" would not have meant "anywhere but here" anyway (pf turns a negated list into one
     * rule per address, and a packet to one of them matches the rule of another).
     */
    static final String SITES_LOCAL = "block return out quick proto { tcp, udp } to (self) port ";
    static final String SITES_MAIL = "block return out quick proto tcp to port 25 user ";
    static final String LOOPBACK = "pass quick on lo0 all";

    /** Kafka's ports: Kafka Connect's REST API, the broker, the controller. */
    static final SortedSet<Integer> KAFKA_PORTS = new TreeSet<>(List.of(8083, 9092, 9093));

    /**
     * Kafka's ports answer only while Kafka's own user listens on them (security review 01/12/2026, F27, F40, F45, F86).
     * They are ports any user may take while Kafka or Kafka Connect is stopped or restarting, and whoever took them got
     * the passwords: the panel's REST password (Basic, in clear on 8083), the panel's and Connect's Kafka passwords (SASL
     * PLAIN, in clear on 9092), and the boot's check of the sites' CDC rights trusted what answered on 8083. pf's "user",
     * on a packet coming in, is the user that listens on its port (pf.conf(5)): with this rule nobody's packet reaches a
     * listener of another user, whoever sends it (the panel, Kafka Connect, kafka-topics), at the kernel, not after a
     * check that a restart could race.
     */
    static final String KAFKA_OWNER = "block return in quick proto tcp to port " + list(KAFKA_PORTS) + " user != ";

    /** pf's table of the addresses MySQL accepts from outside, and the rule that uses it (MysqlClients). */
    static final String MYSQL_TABLE = "<" + org.daemoxcp.web.system.MysqlClients.PF_TABLE + ">";
    static final String FROM_MYSQL_CLIENTS_CORE = "proto tcp from " + MYSQL_TABLE + " to port ";

    /** pf's table of the addresses the sites' FTP server answers to, and the rule that uses it (FtpUsers, FtpServer). */
    static final String FTP_TABLE = "<" + org.daemoxcp.web.system.FtpUsers.PF_TABLE + ">";
    static final String FROM_FTP_CLIENTS_CORE = "proto tcp from " + FTP_TABLE + " to port ";

    /** The rules this class writes: in a file with its HEADER they are recognised and rewritten. */
    private static final List<String> POLICY_PREFIXES = List.of("block in all", "pass out all keep state", METADATA_RULE,
            METADATA_RULE_IPV4, SITES_LOCAL, SITES_MAIL, LOOPBACK, KAFKA_OWNER, "pass in inet proto icmp ", "pass in inet6 proto icmp6", "pass in inet proto udp from port 67 to port 68",
            DHCPV6_RULE,
            "pass in proto tcp to port {", "table " + TABLE + " persist file ", FROM_CLOUDFLARE_RULE,
            "table " + MYSQL_TABLE + " persist file ", "pass in " + FROM_MYSQL_CLIENTS_CORE,
            "pass in inet " + FROM_MYSQL_CLIENTS_CORE, "pass in inet6 " + FROM_MYSQL_CLIENTS_CORE,
            "table " + FTP_TABLE + " persist file ", "pass in " + FROM_FTP_CLIENTS_CORE,
            "pass in inet " + FROM_FTP_CLIENTS_CORE, "pass in inet6 " + FROM_FTP_CLIENTS_CORE,
            // The family the Settings page chose for the sites and the panel (IpFamily), and the refusal of the other
            "pass in inet proto tcp to port {", "pass in inet6 proto tcp to port {",
            "pass in inet " + FROM_CLOUDFLARE_CORE, "pass in inet6 " + FROM_CLOUDFLARE_CORE,
            "block return in inet proto tcp to port {", "block return in inet6 proto tcp to port {");

    /** The web: always 443. Port 80 only while its redirect to HTTPS is on (HttpRedirect, currentPorts). */
    static final SortedSet<Integer> FIXED = new TreeSet<>(List.of(443));

    /**
     * The setting: where the panel's port is let in from. {@link #FROM_CLOUDFLARE} (the default): only Cloudflare's
     * addresses, when the panel's name goes through Cloudflare's proxy; {@link #FROM_EVERYONE}: every address.
     */
    public static final String PANEL_FROM = "panel_port_from";
    public static final String FROM_CLOUDFLARE = "cloudflare", FROM_EVERYONE = "everyone";

    private PfPolicy() {}

    /**
     * For the log, the ports let in only from some addresses: the panel's from Cloudflare's (how many ranges pf's table
     * holds, when it has been read: not -1), MySQL's and the FTP server's from their pages' lists.
     */
    static String withLimits(Ports ports, int cloudflareOnly, int ranges) {
        return (cloudflareOnly > 0 ? ", and the panel's port " + cloudflareOnly + " only from Cloudflare's addresses"
                + (ranges < 0 ? "" : " [" + ranges + " ranges]") : "")
                + (ports.mysql() > 0 ? ", MySQL's port " + ports.mysql() + (org.daemoxcp.web.system.MysqlClients.everyone()
                ? " from every address (the MySQL page's choice: everyone)"
                : " only from the MySQL page's list (" + org.daemoxcp.web.system.MysqlClients.list().size() + " entries)") : "")
                + (ports.ftp() == null ? "" : ", the sites' FTP server " + Ftp.PORT + " and " + Ftp.FILES + " from its users' addresses");
    }

    /**
     * The incoming TCP ports: those of sshd (with 22) separately, the others together; what the sites' users may
     * not reach (SiteRules); and MySQL's port, when MySQL listens beyond this machine, open only to the addresses of
     * the MySQL page's list (-1: closed); and the sites' FTP server's, null when it is off.
     */
    record Ports(SortedSet<Integer> ssh, SortedSet<Integer> services, SiteRules sites, int mysql, Ftp ftp) {
        Ports {
            ssh = new TreeSet<>(ssh);
            ssh.add(22);
            services = new TreeSet<>(services);
            services.addAll(FIXED);
            services.removeAll(ssh);
            if (sites == null) sites = SiteRules.NONE;
        }

        Ports(SortedSet<Integer> ssh, SortedSet<Integer> services, SiteRules sites, int mysql) {
            this(ssh, services, sites, mysql, null);
        }

        /** The same, with the FTP server's ports. */
        Ports withFtp(Ftp ftp) {
            return new Ports(ssh, services, sites, mysql, ftp);
        }

        Ports(SortedSet<Integer> ssh, SortedSet<Integer> services, SiteRules sites) {
            this(ssh, services, sites, -1);
        }

        Ports(SortedSet<Integer> ssh, SortedSet<Integer> services) {
            this(ssh, services, SiteRules.NONE, -1);
        }
    }

    /**
     * The sites' FTP server turned on, and the sites' users an FTP user enters as. The files' ports are opened by the
     * server's process that has already become that user (pf's "user" is the owner of the socket that listens): for
     * anybody else's program that listens there they stay closed, as they were before there was an FTP server.
     */
    public record Ftp(SortedSet<Integer> uids) {
        public Ftp {
            uids = new TreeSet<>(uids);
        }

        static final int PORT = org.daemoxcp.web.system.FtpJail.PORT;
        static final String FILES = org.daemoxcp.web.system.FtpJail.DATA_FROM + ":" + org.daemoxcp.web.system.FtpJail.DATA_TO;
    }

    /**
     * The sites' users (their uids) and the ports of this machine they may not reach: the panel's, Kafka's (9092,
     * 9093) and Kafka Connect's REST API (8083). 28/11/2026, security review, group C: until then the loopback was not
     * filtered ("set skip on lo"), and a site's PHP reached the panel's port at 127.0.0.1, round Cloudflare and the
     * address list, and Kafka's ports; and it could send mail straight to other servers' port 25 from the server's
     * address. MySQL stays open to them (their databases), and so do 465 and 587 (mail through a provider). pf's
     * "user" matches the owner of the socket (pf.conf(5)); the sites' users have no common range of uids, so they
     * are listed.
     */
    record SiteRules(SortedSet<Integer> uids, int panelPort, int kafkaUid) {
        static final SiteRules NONE = new SiteRules(new TreeSet<>(), -1);

        SiteRules {
            uids = new TreeSet<>(uids);
        }

        /** Without Kafka's user: no rule for Kafka's ports. */
        SiteRules(SortedSet<Integer> uids, int panelPort) {
            this(uids, panelPort, -1);
        }

        /** The local ports closed to the sites' users. */
        SortedSet<Integer> localPorts() {
            SortedSet<Integer> out = new TreeSet<>(List.of(8083, 9092, 9093));
            if (panelPort > 0) out.add(panelPort);
            return out;
        }
    }


    static String list(SortedSet<Integer> ports) {
        StringBuilder b = new StringBuilder("{ ");
        for (int p : ports) b.append(b.length() > 2 ? ", " : "").append(p);
        return b.append(" }").toString();
    }

    /** The panel's pf.conf, with every port open to every address. Pure function. */
    static String render(Ports p) {
        return render(p, -1);
    }

    /**
     * The panel's pf.conf. {@code cloudflareOnly} is the panel's port when only Cloudflare's addresses may reach it
     * (it leaves the list of the others), or -1. Pure function.
     */
    static String render(Ports p, int cloudflareOnly) {
        return render(p, cloudflareOnly, "");
    }

    /**
     * As above, with the family the sites and the panel accept (IpFamily.pfKeyword): "", "inet " or "inet6 ". The
     * services listen on both families; pf alone decides, with a refusal at once on the other family (block return:
     * a browser trying it moves to the other without waiting). SSH never takes a family. Pure function.
     */
    static String render(Ports p, int cloudflareOnly, String family) {
        String fam = family == null ? "" : family;
        SortedSet<Integer> others = new TreeSet<>(p.services());
        if (cloudflareOnly > 0) others.remove(cloudflareOnly);
        StringBuilder b = new StringBuilder();
        b.append(HEADER).append('\n');
        b.append("#\n");
        b.append("# Incoming, only the list at the bottom passes, the rest is dropped; outgoing, everything passes but what\n");
        b.append("# the lines before the list refuse: the provider's metadata to who is not root, and to the sites' users\n");
        b.append("# port 25 and what of this machine is not for them.\n");
        b.append("# Before the list, fail2ban's blocks, which decide at once (quick). The panel rewrites this file at\n");
        b.append("# every start from its configuration (PfPolicy); if you add rules of your own, it no longer\n");
        b.append("# touches it and says so in the log.\n\n");
        if (cloudflareOnly > 0) {
            b.append("# Cloudflare's addresses, kept up to date by the panel from cloudflare.com/ips-v4 and ips-v6.\n");
            b.append("table ").append(TABLE).append(" persist file \"")
                    .append(org.daemoxcp.web.system.CloudflareRanges.TABLE_FILE).append("\"\n\n");
        }
        if (p.mysql() > 0) {
            b.append("# The addresses MySQL accepts from outside: the MySQL page's list (Remote connections).\n");
            b.append("table ").append(MYSQL_TABLE).append(" persist file \"")
                    .append(org.daemoxcp.web.system.MysqlClients.tableFile).append("\"\n\n");
        }
        if (p.ftp() != null) {
            b.append("# The addresses the sites' FTP server answers to: its users' (every address if one has none written).\n");
            b.append("table ").append(FTP_TABLE).append(" persist file \"")
                    .append(org.daemoxcp.web.system.FtpUsers.tableFile).append("\"\n\n");
        }
        boolean kafka = p.sites().kafkaUid() >= 0;
        if (p.sites().uids().isEmpty() && !kafka) {
            b.append("# The loopback is not filtered.\nset skip on lo\n\n");
        } else {
            if (!p.sites().uids().isEmpty()) {
                String users = list(p.sites().uids());
                SortedSet<Integer> closed = p.sites().localPorts();
                // A site's program that keeps connections to it open from here would take the places of who comes from outside.
                if (p.ftp() != null) closed.add(Ftp.PORT);
                b.append("# The sites' users (PHP and cron of each site run as their own user): on this machine they reach MySQL,\n");
                b.append("# not the panel nor Kafka").append(p.ftp() == null ? "" : " nor the FTP server").append("; mail goes through a provider (465, 587), never straight to a port 25.\n");
                b.append(SITES_LOCAL).append(list(closed)).append(" user ").append(users).append('\n');
                b.append(SITES_MAIL).append(users).append('\n');
            }
            if (kafka) {
                b.append("# Kafka's ports reach only Kafka's user: whoever takes one while Kafka or Kafka Connect restarts gets\n");
                b.append("# nothing, not the passwords that go to them.\n");
                b.append(KAFKA_OWNER).append(p.sites().kafkaUid()).append('\n');
            }
            b.append("# The rest of the loopback passes, as before.\n").append(LOOPBACK).append("\n\n");
        }
        b.append("# fail2ban's blocks (block in quick, from the pf action of its jails).\n");
        b.append(Fail2ban.PF_ANCHOR).append("\n\n");
        b.append("# The rest: incoming, only what is needed.\n");
        b.append("block in all\n");
        b.append("pass out all keep state\n\n");
        b.append("# The provider's metadata service for root only: it holds the configuration the server was\n");
        b.append("# created with, root password included, and the sites' code runs on this machine.\n");
        b.append(METADATA_RULE).append("\n\n");
        b.append("# Without these the machine loses the network: essential ICMP, IPv6 (neighbours, routers), the DHCP and\n");
        b.append("# DHCPv6 replies.\n");
        b.append("pass in inet proto icmp icmp-type { echoreq, unreach, timex, paramprob }\n");
        b.append("pass in inet6 proto icmp6\n");
        b.append("pass in inet proto udp from port 67 to port 68\n");
        b.append(DHCPV6_RULE).append("\n\n");
        b.append("# SSH: sshd's ports, open to everyone as before, and without state, as before pf had rules: a\n");
        b.append("# session already open when this file is loaded goes on.\n");
        b.append("pass in proto tcp to port ").append(list(p.ssh())).append(" flags any no state\n\n");
        b.append("# The web (443; 80 only while the Settings page sends http:// to https://) and the panel.\n");
        if (!fam.isEmpty())
            b.append("# They accept ").append("inet ".equals(fam) ? "IPv4" : "IPv6").append(" only (Settings, Server addresses); SSH is not part of it.\n");
        b.append("pass in ").append(fam).append("proto tcp to port ").append(list(others)).append(" keep state\n");
        if (cloudflareOnly > 0) {
            b.append("\n# The panel: its name goes through Cloudflare's proxy, so only Cloudflare's addresses reach its port.\n");
            b.append("# To let every address in (from the server's terminal, as root, in the panel's folder):\n");
            b.append("#   java -jar ").append(Product.SLUG).append(".jar --panel-port everyone\n");
            b.append("pass in ").append(fam).append(FROM_CLOUDFLARE_CORE).append(list(new TreeSet<>(List.of(cloudflareOnly)))).append(" keep state\n");
        }
        if (p.mysql() > 0) {
            b.append("\n# MySQL, only while the MySQL page's \"Remote connections\" switch is on, and only from the addresses of\n");
            b.append("# its list (none written: nobody from outside).\n");
            b.append("pass in ").append(fam).append(FROM_MYSQL_CLIENTS_CORE).append(p.mysql()).append(" keep state\n");
        }
        if (p.ftp() != null) {
            b.append("\n# The sites' FTP server, only while the FTP users page has it on: its commands' port and its files' ports.\n");
            b.append("# The second only where the site's own user of an FTP user listens: no other program is reached there.\n");
            b.append("pass in ").append(fam).append(FROM_FTP_CLIENTS_CORE).append(Ftp.PORT).append(" keep state\n");
            if (!p.ftp().uids().isEmpty())
                b.append("pass in ").append(fam).append(FROM_FTP_CLIENTS_CORE).append(Ftp.FILES).append(" user ").append(list(p.ftp().uids())).append(" keep state\n");
        }
        String closed = "inet ".equals(fam) ? "inet6 " : "inet6 ".equals(fam) ? "inet " : null;
        if (closed != null) {
            SortedSet<Integer> refused = new TreeSet<>(p.services());
            if (p.mysql() > 0) refused.add(p.mysql());
            if (p.ftp() != null) refused.add(Ftp.PORT);
            b.append("\n# The other family: a refusal at once, not silence (whoever tries it moves to the other without waiting).\n");
            b.append("block return in ").append(closed).append("proto tcp to port ").append(list(refused)).append('\n');
        }
        return b.toString();
    }

    /**
     * The new pf.conf, or null if this is not a pf.conf of the panel: the first line is a different one, or there is a
     * rule the panel does not write. The other comments do not count (they are rewritten). Pure function.
     */
    static String transform(String current, Ports p) {
        return transform(current, p, -1);
    }

    /** As above, with the panel's port only from Cloudflare when {@code cloudflareOnly} is a port. Pure function. */
    static String transform(String current, Ports p, int cloudflareOnly) {
        return transform(current, p, cloudflareOnly, "");
    }

    /** As above, with the family the sites and the panel accept (IpFamily.pfKeyword). Pure function. */
    static String transform(String current, Ports p, int cloudflareOnly, String family) {
        if (current == null) return null;
        String first = current.lines().filter(l -> !l.isBlank()).findFirst().orElse("").trim();
        boolean ours = first.equals(HEADER);
        if (!ours && !first.equals(FAIL2BAN_HEADER) && !first.equals(LEGACY_FAIL2BAN_HEADER)) return null;
        for (String line : current.split("\n")) {
            String t = line.trim().replaceAll("\\s+", " ");
            if (t.isEmpty() || t.startsWith("#")) continue;
            if (PANEL_RULES.contains(t)) continue;
            if (ours && POLICY_PREFIXES.stream().anyMatch(t::startsWith)) continue;
            return null;
        }
        return render(p, cloudflareOnly, family);
    }

    /** The TCP ports sshd listens on now, from the output of sockstat -46l -P tcp. Pure function. */
    static SortedSet<Integer> sshPorts(String sockstat) {
        SortedSet<Integer> out = new TreeSet<>();
        if (sockstat == null) return out;
        for (String line : sockstat.split("\n")) {
            String[] f = line.trim().split("\\s+");
            if (f.length < 6 || !f[1].equals("sshd")) continue;
            String local = f[5];
            int colon = local.lastIndexOf(':');
            if (colon < 0) continue;
            try {
                int port = Integer.parseInt(local.substring(colon + 1));
                if (port > 0 && port < 65536) out.add(port);
            } catch (NumberFormatException ignored) {
                // not a port
            }
        }
        return out;
    }

    /**
     * The current ports: sshd from sockstat, the panel from its configuration, MySQL if it is open to others; null when
     * the sites' users could not be read (siteUids): pf.conf is then left as it is.
     */
    static Ports currentPorts() {
        SortedSet<Integer> sites = siteUids();
        if (sites == null) return null;
        return portsFor(sshPorts(Shell.run(Duration.ofSeconds(15), "sockstat", "-46l", "-P", "tcp").output()), panelPort(),
                MysqlListen.remotePort(), org.daemoxcp.web.system.HttpRedirect.on(), sites, kafkaUid())
                .withFtp(org.daemoxcp.web.system.FtpServer.pfPorts());
    }

    static Path passwd = Path.of("/etc/passwd");

    /** The uid of Kafka's user (the port's kafka), -1 without one. */
    static int kafkaUid() {
        try {
            for (String l : Files.readAllLines(passwd, StandardCharsets.UTF_8)) {
                String[] f = l.split(":", -1);
                if (f.length >= 3 && f[0].equals("kafka") && f[2].matches("[0-9]{1,9}")) return Integer.parseInt(f[2]);
            }
        } catch (Exception e) {
            LOGGER.warning("[PfPolicy] " + passwd + " not read: " + e.getClass().getSimpleName());
        }
        return -1;
    }

    /**
     * The ports from what was read: the panel's port open to every address (pf may keep it to Cloudflare's), 80 only
     * while its redirect to HTTPS is on (26/11/2026), and MySQL's port never among them: only from the MySQL page's
     * list, in its own rule (MysqlClients, 29/11/2026). Pure function.
     */
    static Ports portsFor(SortedSet<Integer> ssh, int panel, int mysqlRemote, boolean http80, SortedSet<Integer> siteUids) {
        return portsFor(ssh, panel, mysqlRemote, http80, siteUids, -1);
    }

    /** The same, with Kafka's user (its uid, -1 without Kafka). Pure function. */
    static Ports portsFor(SortedSet<Integer> ssh, int panel, int mysqlRemote, boolean http80, SortedSet<Integer> siteUids, int kafkaUid) {
        SortedSet<Integer> services = new TreeSet<>();
        if (panel > 0) services.add(panel);
        if (http80) services.add(80);
        return new Ports(ssh, services, new SiteRules(siteUids, panel, kafkaUid), mysqlRemote);
    }

    /**
     * The uids of the users the panel made for the sites; null when /etc/passwd was not read. Until 18/12/2026 that was
     * none, and pf.conf was written again without the sites' rules: port 25 and the panel's ports open to their PHP.
     */
    static SortedSet<Integer> siteUids() {
        SortedSet<Integer> out = new TreeSet<>();
        try {
            List<org.daemoxcp.web.system.SiteUser.User> all = org.daemoxcp.web.system.SiteUser.allUsers();
            if (all == null) return null;
            java.util.Map<String, String> sites = org.daemoxcp.web.system.SiteUser.sitesByUser(all);
            for (org.daemoxcp.web.system.SiteUser.User u : all)
                if (sites.containsKey(u.name()) && u.uid() >= 1000) out.add(u.uid());
        } catch (Exception e) {
            LOGGER.warning("[PfPolicy] the sites' users not read: " + e.getMessage());
            return null;
        }
        return out;
    }

    /** The panel's port from its configuration, or -1. */
    static int panelPort() {
        if (org.daemoxcp.web.Main.dbManager == null) return -1;
        try (java.sql.ResultSet r = org.daemoxcp.web.Main.dbManager.get_data_config()) {
            String v = r != null && r.next() ? r.getString("panel_port") : null;
            if (v == null || !v.trim().matches("[0-9]{1,5}")) return -1;
            int p = Integer.parseInt(v.trim());
            return p > 0 && p < 65536 ? p : -1;
        } catch (Exception e) {
            return -1;
        }
    }

    /**
     * True if the rules in the kernel (pfctl -sr) let in that TCP port. pfctl prints a port by its name when
     * /etc/services has one (measured on the VM on 2026-11-24: 22 is "ssh", 80 "http", 443 "https", 3306 "mysql"),
     * by its number otherwise.
     */
    static boolean letsIn(String rules, int port) {
        return letsIn(rules, port, serviceNames(port));
    }

    /** As above, with the names the port has. Pure function. */
    static boolean letsIn(String rules, int port, java.util.Set<String> names) {
        if (rules == null) return false;
        String number = String.valueOf(port);
        for (String line : rules.split("\n")) {
            String t = line.trim();
            if (!t.startsWith("pass in") || !t.contains("proto tcp")) continue;
            Matcher m = Pattern.compile("port = (\\S+)").matcher(t);
            while (m.find()) {
                String v = m.group(1);
                if (v.equals(number) || names.contains(v)) return true;
            }
            Matcher set = Pattern.compile("port \\{([^}]*)\\}").matcher(t);
            while (set.find()) {
                for (String v : set.group(1).trim().split("[\\s,]+"))
                    if (v.equals(number) || names.contains(v)) return true;
            }
        }
        return false;
    }

    /** The names of a TCP port in /etc/services (the name and its aliases), as pfctl may print them. */
    static java.util.Set<String> serviceNames(int port) {
        try {
            return namesIn(Files.readString(Path.of("/etc/services"), StandardCharsets.UTF_8), port);
        } catch (Exception e) {
            return java.util.Set.of();
        }
    }

    /** The names of a TCP port in the text of /etc/services. Pure function. */
    static java.util.Set<String> namesIn(String services, int port) {
        java.util.Set<String> names = new java.util.LinkedHashSet<>();
        if (services == null) return names;
        String wanted = port + "/tcp";
        for (String line : services.split("\n")) {
            int hash = line.indexOf('#');
            String[] f = (hash < 0 ? line : line.substring(0, hash)).trim().split("\\s+");
            if (f.length < 2 || !f[1].equals(wanted)) continue;
            names.add(f[0]);
            for (int i = 2; i < f.length; i++) names.add(f[i]);
        }
        return names;
    }

    /** What apply() does with pf once the new file is in place. */
    enum Mode {
        /** pf is on: the new rules are loaded (pfctl -f). */
        LOAD,
        /** There was no pf.conf and pf was off: pf is turned on with the new file (sysrc pf_enable, service pf start). */
        START,
        /** pf is off with a pf.conf of the panel: someone turned it off, it stays off; the file is ready for when it is on. */
        WRITE_ONLY
    }

    /**
     * At every start (menu and service, as root), and after the MySQL page's switch: the panel's pf.conf with the
     * current ports. The second time, if nothing has changed, it does nothing.
     */
    public static synchronized void ensure() {
        try {
            if (!Files.isExecutable(Path.of(PFCTL))) return;
            if ("1".equals(Shell.run(Duration.ofSeconds(10), "sysctl", "-n", "security.jail.jailed").outputTrim())) return;
            if (panelPort() <= 0) {
                // Without the panel's port the new rules would shut the panel out: better no change at all.
                LOGGER.warning("[PfPolicy] the panel's port cannot be read from its configuration: pf not changed");
                return;
            }
            boolean running = pfRunning();
            Ports ports = currentPorts();
            if (ports == null) {
                LOGGER.warning("[PfPolicy] /etc/passwd not read (the sites' users): pf not changed");
                return;
            }
            // pf.conf loads MySQL's table from its file: the file must be there first, even empty.
            if (ports.mysql() > 0) org.daemoxcp.web.system.MysqlClients.ensureAtBoot();
            if (ports.ftp() != null) org.daemoxcp.web.system.FtpUsers.tableAtBoot();
            int cloudflareOnly = cloudflareOnlyPort();
            // pf.conf loads the table from its file: it must be there, with the list in use, before pf reads it. If the
            // file changed (the list was updated while the panel was off), the table pf holds is an old one: replaced.
            if (cloudflareOnly > 0 && org.daemoxcp.web.system.CloudflareRanges.writeTableAtBoot() && running) {
                String r = org.daemoxcp.web.system.CloudflareRanges.reloadPfTable();
                if (!r.isEmpty()) LOGGER.info("[PfPolicy] Cloudflare's addresses changed while the panel was off" + r);
            }
            if (!Files.isRegularFile(pfConf)) {
                if (running) {
                    // pf on with rules loaded from somewhere else (pfctl -f by hand): not ours to replace.
                    LOGGER.info("[PfPolicy] pf is on without " + pfConf + ": left as it is");
                    return;
                }
                apply(null, render(ports, cloudflareOnly, org.daemoxcp.web.system.IpFamily.pfKeyword()), ports, Mode.START, cloudflareOnly);
                return;
            }
            String current = Files.readString(pfConf, StandardCharsets.UTF_8);
            String next = transform(current, ports, cloudflareOnly, org.daemoxcp.web.system.IpFamily.pfKeyword());
            if (next == null) {
                LOGGER.info("[PfPolicy] " + pfConf + " has rules the panel does not write: left as it is, every port it"
                        + " lets in stays open");
                return;
            }
            if (next.equals(current)) return;
            apply(current, next, ports, running ? Mode.LOAD : Mode.WRITE_ONLY, cloudflareOnly);
        } catch (Exception e) {
            LOGGER.warning("[PfPolicy] not applied: " + e.getMessage());
        }
    }

    public static boolean pfRunning() {
        // pfctl -s info exits 0 even with pf loaded and off: the status line is what tells.
        return Shell.run(Duration.ofSeconds(15), PFCTL, "-s", "info").output().contains("Status: Enabled");
    }

    /** Writes the new pf.conf and, by mode, loads it or turns pf on with it. current is null when there was none. */
    private static void apply(String current, String next, Ports ports, Mode mode, int cloudflareOnly) throws Exception {
        // pfctl talks to the kernel through /dev/pf: without the module not even the syntax test starts. Loading it
        // applies no rule (pf loaded and off does not look at the traffic).
        if (!Shell.run(Duration.ofSeconds(10), "kldstat", "-q", "-m", "pf").success())
            Shell.run(Duration.ofSeconds(20), "kldload", "pf");
        // The fixed name of the new file until 18/12/2026, left by a write stopped half way.
        org.daemoxcp.web.system.AtomicReplace.removeOldCopy(pfConf.resolveSibling(pfConf.getFileName() + "." + Product.SLUG + "-new"));
        String enabledBefore = Shell.run(Duration.ofSeconds(15), "sysrc", "-n", "pf_enable").outputTrim();
        // One writer of pf.conf (PfConfFile, #320): checked by pfctl -nf, the one before copied aside, moved in one step.
        PfConfFile.Replaced replaced = PfConfFile.replace(pfConf, next);
        if (!replaced.done()) {
            LOGGER.warning("[PfPolicy] the new pf.conf was refused by pfctl, nothing changed: " + replaced.refused());
            return;
        }
        Path backup = replaced.backup();
        SortedSet<Integer> others = new TreeSet<>(ports.services());
        if (cloudflareOnly > 0) others.remove(cloudflareOnly);
        if (mode == Mode.WRITE_ONLY) {
            LOGGER.info("[PfPolicy] DONE: " + pfConf + " rewritten (SSH " + list(ports.ssh()) + ", " + list(others) + withLimits(ports, cloudflareOnly, -1)
                    + "), but pf is off and stays off: the rules apply when it is turned on (service pf start)."
                    + (backup == null ? "" : " The previous pf.conf is " + backup));
            return;
        }
        Shell.Result load = mode == Mode.START
                ? Shell.runShell(Duration.ofSeconds(60), "sysrc pf_enable=YES && service pf start")
                : Shell.run(Duration.ofSeconds(30), PFCTL, "-f", pfConf.toString());
        String rules = Shell.run(Duration.ofSeconds(15), PFCTL, "-sr").output();
        int panel = panelPort();
        boolean on = pfRunning();
        boolean sshOpen = ports.ssh().stream().allMatch(p -> letsIn(rules, p));
        boolean panelOpen = panel > 0 && letsIn(rules, panel);
        boolean policy = rules.contains("block drop in all");
        // With the panel's port only from Cloudflare, the table must hold the list: an empty one would shut the panel out.
        int inTable = cloudflareOnly > 0 ? tableSize() : -1;
        boolean table = cloudflareOnly <= 0 || inTable >= org.daemoxcp.web.system.TrustedProxy.MIN_CREDIBLE;
        if (load.success() && on && sshOpen && panelOpen && policy && table) {
            LOGGER.info("[PfPolicy] DONE: pf " + (mode == Mode.START ? "turned on; it " : "") + "lets in only SSH "
                    + list(ports.ssh()) + ", " + list(others) + withLimits(ports, cloudflareOnly, inTable) + ", essential ICMP, IPv6 neighbours and DHCP"
                    + " replies; the rest is dropped." + (backup == null ? "" : " The previous pf.conf is " + backup));
            return;
        }
        String why = !load.success() ? "pf refused it (" + load.outputTrim() + ")" : !on ? "pf is not on"
                : !sshOpen ? "SSH is not let in" : !panelOpen ? "the panel's port is not let in"
                : !policy ? "the policy is missing" : "pf's table of Cloudflare's addresses has " + inTable + " ranges";
        if (mode == Mode.START) {
            // Back to no pf.conf and pf off, with pf_enable as it was.
            Shell.run(Duration.ofSeconds(30), PFCTL, "-d");
            Files.deleteIfExists(pfConf);
            if (enabledBefore.isEmpty() || enabledBefore.contains("unknown variable"))
                Shell.run(Duration.ofSeconds(30), "sysrc", "-x", "pf_enable");
            // The value read before, written back into rc.conf (which sh reads at boot): a word only (YES, NO...).
            else if (enabledBefore.matches("[A-Za-z]{1,8}")) Shell.run(Duration.ofSeconds(30), "sysrc", "pf_enable=" + enabledBefore);
            else Shell.run(Duration.ofSeconds(30), "sysrc", "-x", "pf_enable");
        } else {
            // In one step, as it was (PfConfFile, #320): until 18/12/2026 written over pf.conf in place.
            PfConfFile.putBack(pfConf, current);
            Shell.run(Duration.ofSeconds(30), PFCTL, "-f", pfConf.toString());
        }
        LOGGER.warning("[PfPolicy] ROLLED_BACK: " + why + "; back to " + (mode == Mode.START
                ? "no pf.conf and pf off" : "the previous pf.conf") + ".");
    }

    /** The number of ranges in pf's table of Cloudflare's addresses, or -1 if pf does not have it. */
    static int tableSize() {
        Shell.Result r = Shell.run(Duration.ofSeconds(15), PFCTL, "-t", org.daemoxcp.web.system.CloudflareRanges.PF_TABLE, "-T", "show");
        return r.success() ? (int) r.output().lines().filter(l -> !l.isBlank()).count() : -1;
    }

    /** Where the panel's port is let in from, by the setting: {@link #FROM_CLOUDFLARE} unless it says otherwise. */
    public static String panelFrom() {
        try {
            String v = org.daemoxcp.web.Main.dbManager == null ? null : org.daemoxcp.web.Main.dbManager.setting(PANEL_FROM, FROM_CLOUDFLARE);
            return FROM_EVERYONE.equals(v) ? FROM_EVERYONE : FROM_CLOUDFLARE;
        } catch (Exception e) {
            return FROM_CLOUDFLARE;
        }
    }

    /** The panel's name, from its configuration, or empty: for the family's warnings (IpFamily). */
    public static String panelName() {
        return panelHost();
    }

    /** The panel's name, from its configuration, or empty. */
    static String panelHost() {
        if (org.daemoxcp.web.Main.dbManager == null) return "";
        try (java.sql.ResultSet r = org.daemoxcp.web.Main.dbManager.get_data_config()) {
            String v = r != null && r.next() ? r.getString("panel_ip") : null;
            return v == null ? "" : v.trim();
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * The panel's port when only Cloudflare's addresses may reach it (the setting and the name say so), otherwise -1. If
     * the name cannot be resolved now (the DNS does not answer, often right after a reboot), pf keeps what it has: a
     * moment without DNS must not open the panel to everyone, nor close it (found while porting this to DaemoxCP Mail).
     */
    static int cloudflareOnlyPort() {
        int port = panelPort();
        if (port <= 0 || FROM_EVERYONE.equals(panelFrom())) return -1;
        Boolean via = org.daemoxcp.web.system.CloudflareRanges.throughCloudflare(panelHost());
        if (via == null) return ruleInPf() ? port : -1;
        return via ? port : -1;
    }

    /** True if the panel's pf.conf has the rule of the panel's port from Cloudflare's table. */
    static boolean ruleInPf() {
        try {
            if (!Files.isRegularFile(pfConf)) return false;
            for (String line : Files.readString(pfConf, StandardCharsets.UTF_8).split("\n"))
                if (line.trim().startsWith("pass in ") && line.contains(FROM_CLOUDFLARE_CORE)) return true;
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Every hour, from CloudflareRanges' scheduler: if the name started or stopped going through Cloudflare's proxy (or
     * the DNS did not answer at startup), pf is written again. Quiet when nothing changes, and a pf.conf with someone
     * else's rules is not said again every hour.
     */
    public static void follow() {
        try {
            int port = cloudflareOnlyPort();
            if (ruleInPf() == port > 0) return;
            Ports ports = currentPorts();
            if (ports == null) return;
            if (Files.isRegularFile(pfConf) && transform(Files.readString(pfConf, StandardCharsets.UTF_8), ports, port) == null) return;
            ensure();
        } catch (Exception e) {
            // unreadable: nothing to follow
        }
    }

    /**
     * What the Settings page and the terminal say about the panel's port: the setting, the name and whether it goes
     * through Cloudflare now, and whether pf.conf has the rule.
     */
    public static org.json.JSONObject panelPortStatus() {
        String host = panelHost();
        Boolean via = org.daemoxcp.web.system.CloudflareRanges.throughCloudflare(host);
        return new org.json.JSONObject().put("success", true).put("port", panelPort()).put("from", panelFrom())
                .put("name", host).put("viaCloudflare", Boolean.TRUE.equals(via)).put("resolved", via != null)
                .put("cloudflareOnly", ruleInPf());
    }

    /** True if the rules in the kernel let that TCP port in (pfctl -sr). */
    public static boolean portOpen(int port) {
        return letsIn(Shell.run(Duration.ofSeconds(15), PFCTL, "-sr").output(), port);
    }

    /** The setting changed (Settings page, terminal), and pf written again with it at once. */
    public static org.json.JSONObject setPanelFrom(String value) {
        if (!FROM_CLOUDFLARE.equals(value) && !FROM_EVERYONE.equals(value))
            return new org.json.JSONObject().put("success", false).put("error", "panel_port_from: " + FROM_CLOUDFLARE + " or " + FROM_EVERYONE);
        if (org.daemoxcp.web.Main.dbManager == null || !org.daemoxcp.web.Main.dbManager.saveSetting(PANEL_FROM, value))
            return new org.json.JSONObject().put("success", false).put("error", "the setting could not be saved");
        ensure();
        return panelPortStatus();
    }
}
