package org.daemoxcp.web.system;

import org.daemoxcp.web.util.HostLiteral;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import org.daemoxcp.web.handlers.kafka.KafkaApi;

/**
 * IPv6 for what goes out of the panel, and IPv6 addresses in the host fields (26/11/2026). Without a network: the
 * sockets are on this machine's loopback, nothing asks the DNS.
 *
 * <ol>
 *   <li>HostLiteral: an IPv6 address bare or in brackets, in its short form (RFC 5952); brackets in a URL; a host
 *       field that refuses instead of cleaning.</li>
 *   <li>Outbound: IPv6 first only with no IPv4 default route and an IPv6 one; what route prints.</li>
 *   <li>SmtpClient: the first address of each family; the other family when the first does not answer; the host
 *       field.</li>
 *   <li>The connectors: Debezium takes names only, so another machine's IPv6 address is refused with its own message;
 *       this machine however ::1 is written; brackets for the JDBC URL.</li>
 *   <li>MySQL's certificate and the console: an IPv6 address as an IP, not as a DNS name; the console's field.</li>
 * </ol>
 *
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.Ipv6OutboundTest
 */
public class Ipv6OutboundTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    public static void main(String[] args) throws Exception {
        System.out.println("== 1. HostLiteral ==");
        check("bare: the short form", "2001:db8::10".equals(HostLiteral.ipv6("2001:db8::10")));
        check("  in brackets, uppercase, every zero written: the same text",
                "2001:db8::10".equals(HostLiteral.ipv6("[2001:DB8:0:0:0:0:0:10]")));
        check("  ::1 and :: as themselves", "::1".equals(HostLiteral.ipv6("0:0:0:0:0:0:0:1")) && "::".equals(HostLiteral.ipv6("::")));
        check("  the longest run of zeros, the first when two are as long (RFC 5952 4.2.3)",
                "2001:db8::1:0:0:1".equals(HostLiteral.ipv6("2001:db8:0:0:1:0:0:1"))
                        && "2001:0:0:1::1".equals(HostLiteral.ipv6("2001:0:0:1:0:0:0:1")));
        check("  a single zero group is not shortened (RFC 5952 4.2.2)",
                "2001:db8:0:1:1:1:1:1".equals(HostLiteral.ipv6("2001:db8:0:1:1:1:1:1")));
        check("  ending in zeros: 1::", "1::".equals(HostLiteral.ipv6("1:0:0:0:0:0:0:0")));
        check("not IPv6: a zone, an IPv4-mapped address, a name, an IPv4 address, garbage",
                HostLiteral.ipv6("fe80::1%vtnet0") == null && HostLiteral.ipv6("::ffff:192.0.2.1") == null
                        && HostLiteral.ipv6("db.example.com") == null && HostLiteral.ipv6("192.0.2.1") == null
                        && HostLiteral.ipv6("2001:db8::g") == null && HostLiteral.ipv6("[2001:db8::1") == null
                        && HostLiteral.ipv6(null) == null && HostLiteral.ipv6("") == null);
        check("forUrl: IPv6 in brackets, a name and an IPv4 address as they are",
                "[2001:db8::10]".equals(HostLiteral.forUrl("2001:db8::10")) && "[::1]".equals(HostLiteral.forUrl("[::1]"))
                        && "db.example.com".equals(HostLiteral.forUrl("db.example.com")) && "192.0.2.1".equals(HostLiteral.forUrl("192.0.2.1")));
        check("field: a name and an IPv4 address as typed, IPv6 short without brackets",
                "db.example.com".equals(HostLiteral.field("db.example.com")) && "192.0.2.1".equals(HostLiteral.field("192.0.2.1"))
                        && "2001:db8::10".equals(HostLiteral.field("[2001:DB8::10]")));
        check("  refused, never cleaned: options for the driver, spaces, slashes, empty, too long",
                HostLiteral.field("db?allowLoadLocalInfile=true") == null && HostLiteral.field("db example") == null
                        && HostLiteral.field("db/x") == null && HostLiteral.field("") == null && HostLiteral.field(null) == null
                        && HostLiteral.field("a".repeat(254)) == null && HostLiteral.field("fe80::1%vtnet0") == null);

        System.out.println("\n== 2. Outbound ==");
        check("IPv6 first only without an IPv4 route and with an IPv6 one",
                Outbound.ipv6First(false, true) && !Outbound.ipv6First(true, true) && !Outbound.ipv6First(true, false)
                        && !Outbound.ipv6First(false, false));
        check("route -n get: exit 0 with an interface is a route",
                Outbound.hasRoute(0, "   route to: 0.0.0.0\n    gateway: 192.0.2.1\n  interface: vtnet0\n"));
        check("  'route has not been found' (exit 1), or no interface line: no route",
                !Outbound.hasRoute(1, "route: route has not been found\n") && !Outbound.hasRoute(0, "") && !Outbound.hasRoute(0, null));

        System.out.println("\n== 3. SmtpClient ==");
        InetAddress v4a = InetAddress.getByName("192.0.2.1"), v4b = InetAddress.getByName("192.0.2.2");
        InetAddress v6a = InetAddress.getByName("2001:db8::1"), v6b = InetAddress.getByName("2001:db8::2");
        List<InetAddress> order = SmtpClient.attempts(new InetAddress[]{v6a, v6b, v4a, v4b});
        check("the first address of each family, in the resolver's order", order.equals(List.of(v6a, v4a)));
        check("  one family only: one attempt", SmtpClient.attempts(new InetAddress[]{v4a, v4b}).equals(List.of(v4a)));
        boolean v6 = true;
        try (ServerSocket probe = new ServerSocket(0, 1, InetAddress.getByName("::1"))) {
            // a kernel with IPv6 on the loopback
        } catch (Exception e) {
            v6 = false;
        }
        if (v6) {
            int closed;
            try (ServerSocket tmp = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) { closed = tmp.getLocalPort(); }
            try (ServerSocket listening = new ServerSocket(closed, 1, InetAddress.getByName("::1"))) {
                String via;
                try (Socket s = SmtpClient.connectFirst(List.of(InetAddress.getByName("127.0.0.1"), InetAddress.getByName("::1")), closed, 3000)) {
                    via = s.getInetAddress().getHostAddress();
                } catch (java.io.IOException e) {
                    via = "not connected: " + e.getMessage();
                }
                check("IPv4 refuses, IPv6 answers: connected over IPv6 (" + via + ")", via.startsWith("0:0:0:0:0:0:0:1"));
            }
            boolean thrown = false;
            try {
                SmtpClient.connectFirst(List.of(InetAddress.getByName("127.0.0.1")), closed, 3000).close();
            } catch (java.io.IOException e) {
                thrown = true;
            }
            check("  nobody answers: the error, not a socket", thrown);
        } else {
            System.out.println("  SKIPPED the loopback part: no ::1 on this kernel");
        }
        SmtpClient.Settings st = new SmtpClient.Settings();
        st.sender = "panel@example.com";
        st.host = "2001:db8::25";
        check("the mail server's field takes an IPv6 address", st.validation() == null);
        st.host = "smtp.example.com\r\nRCPT TO:<x@example.com>";
        String newline = st.validation();
        st.host = "smtp.example.com?x";
        String query = st.validation();
        check("  and refuses anything else, not only a new line", newline != null && query != null);
        check("this machine is ::1 however it is written", SmtpClient.isLocal("[::1]") && SmtpClient.isLocal("0:0:0:0:0:0:0:1")
                && !SmtpClient.isLocal("2001:db8::1"));

        System.out.println("\n== 4. The connectors ==");
        check("another machine's IPv6 address: refused with its own message (Debezium takes names only)",
                "server.kafka.param.hostIpv6".equals(KafkaApi.connectorParamsError("orders", "2001:db8::10", 3306, "cdc", "shop", "shop", "required"))
                        && "server.kafka.param.hostIpv6".equals(KafkaApi.connectorParamsError("orders", "[2001:db8::10]", 3306, "cdc", "shop", "shop", "required")));
        check("  ::1 is this machine: taken, however it is written",
                KafkaApi.connectorParamsError("orders", "[::1]", 3306, "cdc", "shop", "shop", "preferred") == null
                        && KafkaApi.connectorParamsError("orders", "0:0:0:0:0:0:0:1", 3306, "cdc", "shop", "shop", "preferred") == null);
        check("  a name (an AAAA record reaches the server over IPv6) and an IPv4 address: taken",
                KafkaApi.connectorParamsError("orders", "db.example.com", 3306, "cdc", "shop", "shop", "required") == null
                        && KafkaApi.connectorParamsError("orders", "192.0.2.10", 3306, "cdc", "shop", "shop", "required") == null);
        check("  options for the driver still refused, and another machine still needs TLS",
                "server.kafka.param.host".equals(KafkaApi.connectorParamsError("orders", "db?allowLoadLocalInfile=true", 3306, "cdc", "shop", "shop", "required"))
                        && "server.kafka.param.sslRemote".equals(KafkaApi.connectorParamsError("orders", "db.example.com", 3306, "cdc", "shop", "shop", "preferred")));
        check("this machine: 127.0.0.1, localhost, ::1 however it is written",
                DebeziumUser.isLocal("::1") && DebeziumUser.isLocal("[::1]") && DebeziumUser.isLocal("0:0:0:0:0:0:0:1")
                        && DebeziumUser.isLocal("localhost") && !DebeziumUser.isLocal("2001:db8::1") && !DebeziumUser.isLocal(null));
        check("hostFor: this machine as 127.0.0.1 (its own user is only there)",
                "127.0.0.1".equals(DebeziumUser.hostFor("::1")) && "127.0.0.1".equals(DebeziumUser.hostFor("localhost")));
        check("  an IPv6 address in brackets, short; a name as it is",
                "[2001:db8::10]".equals(DebeziumUser.hostFor("2001:DB8:0::10")) && "db.example.com".equals(DebeziumUser.hostFor("db.example.com")));

        System.out.println("\n== 5. MySQL's certificate and the console ==");
        String base = "subjectAltName = IP:127.0.0.1,IP:::1,DNS:localhost";
        check("an IPv6 public address as an IP", (base + ",IP:2001:db8::10").equals(MysqlSslDir.subjectAltName("[2001:DB8::10]")));
        check("  IPv4 as an IP, a name as DNS", (base + ",IP:192.0.2.10").equals(MysqlSslDir.subjectAltName("192.0.2.10"))
                && (base + ",DNS:mysql.example.com").equals(MysqlSslDir.subjectAltName("mysql.example.com")));
        check("  this machine is not written twice; a bad value adds nothing", base.equals(MysqlSslDir.subjectAltName("::1"))
                && base.equals(MysqlSslDir.subjectAltName("")) && base.equals(MysqlSslDir.subjectAltName("a b,DNS:evil")));
        check("the console's address field takes IPv6, saved short",
                org.daemoxcp.web.gui.ModifyData.validHost("[2001:db8::10]") && "2001:db8::10".equals(org.daemoxcp.web.gui.ModifyData.hostToSave("[2001:DB8::10]")));
        check("  a name and an IPv4 address as before; anything else refused",
                org.daemoxcp.web.gui.ModifyData.validHost("panel.example.com") && org.daemoxcp.web.gui.ModifyData.validHost("0.0.0.0")
                        && !org.daemoxcp.web.gui.ModifyData.validHost("panel example") && !org.daemoxcp.web.gui.ModifyData.validHost("p/x"));

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
