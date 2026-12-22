package org.daemoxcp.web.webserver;

import java.io.PrintStream;
import java.util.Set;

/**
 * The Host header check: who can talk to the panel.
 *
 * What has to be tested here, and that compiling would not tell:
 *  - with the address configured as 0.0.0.0 the panel refused EVERY request, even from
 *    127.0.0.1, leaving a DEBUG line and nothing else: port open, panel running,
 *    no page. 0.0.0.0 is not a name, it is "listen everywhere", and no browser sends
 *    Host: 0.0.0.0;
 *  - the comparison must be EXACT. Before, it was enough for the Host to CONTAIN the
 *    configured name, and containment is not identity: with panel.example.com configured,
 *    panel.example.com.someoneelse.com passed, a name anyone can register. The rpId and
 *    origin of the passkeys come from Host, so it is not a formality;
 *  - the port is left out of the comparison, because in front of the panel there may be a
 *    proxy that answers on 443;
 *  - an IPv6 Host must be read with the brackets, otherwise "[::1]:2096" becomes a name that
 *    does not exist.
 *
 * Run it from anywhere:
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.webserver.HostCheckTest
 */
public class HostCheckTest {

    static int failed = 0;
    static final PrintStream OUT = System.out;

    static void check(String what, boolean ok) {
        OUT.println((ok ? "  OK   " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static void allowed(String header, String configured) {
        check("\"" + header + "\" with the panel at \"" + configured + "\": passes",
                HostCheck.hostAllowed(header, configured));
    }

    static void refused(String header, String configured) {
        check("\"" + header + "\" with the panel at \"" + configured + "\": REFUSED",
                !HostCheck.hostAllowed(header, configured));
    }

    public static void main(String[] args) {
        OUT.println("\n== The name inside the Host header ==");
        check("name and port", HostCheck.hostName("panel.example.com:2096").equals("panel.example.com"));
        check("only the name", HostCheck.hostName("panel.example.com").equals("panel.example.com"));
        check("upper case: names do not have it", HostCheck.hostName("Panel.Example.COM").equals("panel.example.com"));
        check("the dot of the DNS root does not count", HostCheck.hostName("panel.example.com.").equals("panel.example.com"));
        check("IPv6 in brackets with the port", HostCheck.hostName("[::1]:2096").equals("::1"));
        check("IPv6 in brackets without a port", HostCheck.hostName("[2001:db8::5]").equals("2001:db8::5"));
        check("bare IPv6 is not split on the colons", HostCheck.hostName("2001:db8::5").equals("2001:db8::5"));
        check("spaces around", HostCheck.hostName("  panel.example.com:2096 ").equals("panel.example.com"));
        check("no header", HostCheck.hostName(null).isEmpty());

        OUT.println("\n== A configured name: exact comparison ==");
        allowed("panel.example.com:2096", "panel.example.com");
        allowed("panel.example.com", "panel.example.com");
        allowed("PANEL.example.com:2096", "panel.example.com");
        allowed("panel.example.com:443", "panel.example.com");            // a proxy in front
        refused("panel.example.com.someoneelse.com", "panel.example.com");  // the "contains" hole
        refused("xpanel.example.com", "panel.example.com");
        refused("someoneelse.com", "panel.example.com");
        refused("", "panel.example.com");
        allowed("127.0.0.1:2096", "127.0.0.1");
        refused("localhost", "127.0.0.1");   // name and address are two different things

        OUT.println("\n== 0.0.0.0: \"listen everywhere\", not a name ==");
        check("0.0.0.0 is a wildcard", HostCheck.isWildcardHost("0.0.0.0"));
        check("so are :: and empty", HostCheck.isWildcardHost("::") && HostCheck.isWildcardHost(""));
        check("a real name is not", !HostCheck.isWildcardHost("panel.example.com"));
        allowed("127.0.0.1:2096", "0.0.0.0");
        allowed("localhost:2096", "0.0.0.0");
        allowed("[::1]:2096", "0.0.0.0");
        refused("someoneelse.com", "0.0.0.0");       // any name is still a rebinding
        refused("203.0.113.1:2096", "0.0.0.0");       // an address that does not belong to this machine

        Set<String> mine = HostCheck.localAddresses();
        check("the addresses of this machine are read: " + mine, mine.size() > 1);
        // All of them, not the first: among these there are IPv4 and IPv6, two different paths.
        // An IPv6 address in the Host header goes in square brackets, per RFC 3986.
        for (String ip : mine)
            allowed(ip.indexOf(':') >= 0 ? "[" + ip + "]:2096" : ip + ":2096", "0.0.0.0");

        OUT.println("\n== The same address written in two ways ==");
        check("::1 and 0:0:0:0:0:0:0:1 are the same address",
                HostCheck.literalIp("::1").equals(HostCheck.literalIp("0:0:0:0:0:0:0:1")));
        allowed("[0:0:0:0:0:0:0:1]:2096", "::1");
        allowed("[::1]:2096", "0:0:0:0:0:0:0:1");
        check("a name is not an address", HostCheck.literalIp("panel.example.com") == null);
        // The reason literalIp asks nothing of DNS: "localhost" resolves to
        // 127.0.0.1, and if it resolved it, any name made to point at this machine
        // would pass the check. That is, the rebinding the check defends against.
        check("\"localhost\" is not resolved", HostCheck.literalIp("localhost") == null);
        check("a name that looks like a number is not resolved",
                HostCheck.literalIp("127.0.0.1.example.com") == null);

        OUT.println(failed == 0 ? "\nALL GREEN" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
