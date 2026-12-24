package org.daemoxcp.web.system;

import org.daemoxcp.web.webserver.HostCheck;
import org.daemoxcp.web.webserver.RequestOrigin;
import org.daemoxcp.web.webserver.WebConfig;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Whose address a request is (security review 01/12/2026, F53). Loopback was a trusted proxy: whoever reached the
 * panel's port from the machine itself (a jail's root, a service's user, a site's PHP where pf lets it) wrote any
 * address into CF-Connecting-IP, X-Real-IP or X-Forwarded-For and had it taken as the client's; five refused sign-ins
 * later fail2ban blocked that address on every port (an administrator's, a Cloudflare edge's), and its own blocks and
 * per-address limits were dodged by changing it. A CF-RAY header from loopback also skipped the Host check. Now only
 * Cloudflare's addresses are trusted proxies, and an address of Cloudflare's is written to the sign-in log as edge=, which
 * fail2ban's filter does not read.
 *
 * <p>Requests are FakeExchanges from loopback, from Cloudflare and from outside; the filter is the panel's own, run by
 * the real fail2ban-regex where there is one (the VM).
 *
 * Run it from the project's folder (on the VM for fail2ban-regex):
 *   java -cp tests:daemoxcp-web.jar org.daemoxcp.web.system.ForwardedAddressTest
 */
public class ForwardedAddressTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static FakeExchange from(String tcp, String... headers) {
        FakeExchange e = new FakeExchange("POST", "/api/login/code/verify", "");
        e.ip = tcp;
        // set, not add: the FakeExchange has a Host of its own, which the one given replaces.
        for (int i = 0; i + 1 < headers.length; i += 2) e.requestHeaders.set(headers[i], headers[i + 1]);
        return e;
    }

    static final String[] FORGED = {"CF-Connecting-IP", "198.51.100.77", "X-Real-IP", "198.51.100.78", "X-Forwarded-For", "198.51.100.79"};

    public static void main(String[] args) throws Exception {
        addresses();
        hostCheck();
        log();
        page();
        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static void addresses() {
        System.out.println("\n== 1. Whose address ==");
        for (String lo : new String[]{"127.0.0.1", "127.8.9.10", "::1"}) {
            String got = RequestOrigin.getRealIpAddress(from(lo, FORGED));
            check("from " + lo + " with the three headers forged: the connection's own, " + got,
                    org.daemoxcp.web.system.TrustedProxy.address(got).equals(org.daemoxcp.web.system.TrustedProxy.address(lo)));
            check("  and loopback is no trusted proxy", !TrustedProxy.isTrusted(lo));
        }
        check("from loopback with X-Forwarded-For alone: the connection's own",
                RequestOrigin.getRealIpAddress(from("127.0.0.1", "X-Forwarded-For", "198.51.100.79, 127.0.0.1")).equals("127.0.0.1"));
        check("from Cloudflare (162.158.1.2): CF-Connecting-IP, the visitor's",
                RequestOrigin.getRealIpAddress(from("162.158.1.2", "CF-Connecting-IP", "203.0.113.50")).equals("203.0.113.50"));
        check("from Cloudflare over IPv6 (2400:cb00::1): CF-Connecting-IP",
                TrustedProxy.address(RequestOrigin.getRealIpAddress(from("2400:cb00::1", "CF-Connecting-IP", "2001:db8::50")))
                        .equals(TrustedProxy.address("2001:db8::50")));
        check("from outside (198.51.100.7) with the headers forged: the connection's own",
                RequestOrigin.getRealIpAddress(from("198.51.100.7", FORGED)).equals("198.51.100.7"));
    }

    static void hostCheck() {
        System.out.println("\n== 2. The Host check ==");
        Supplier<JSONObject> before = WebConfig.useSource(() -> new JSONObject().put("panel_host", "panel.example.net").put("panel_port", "2096")
                .put("passkey_names", new org.json.JSONArray().put("old-name.example.net").put("")));
        try {
            check("from loopback, another name with CF-RAY and CF-Connecting-IP: refused",
                    !HostCheck.check_host(from("127.0.0.1", "Host", "other.example.org", "CF-RAY", "8a1b2c3d4e5f6a7b-MXP", "CF-Connecting-IP", "198.51.100.77")));
            // Everyone can point a domain of theirs at Cloudflare to this server: its requests come from Cloudflare's
            // addresses too, past the owner's rule that lets in only their own addresses (found on 23/12/2026).
            check("from Cloudflare, a stranger's name with CF-RAY: REFUSED",
                    !HostCheck.check_host(from("162.158.1.2", "Host", "other.example.org", "CF-RAY", "8a1b2c3d4e5f6a7b-MXP", "CF-Connecting-IP", "203.0.113.50")));
            check("  a stranger's name that contains the panel's: REFUSED",
                    !HostCheck.check_host(from("162.158.1.2", "Host", "panel.example.net.other.example.org:2096", "CF-RAY", "8a1b2c3d4e5f6a7b-MXP")));
            check("from Cloudflare, the panel's name: passes",
                    HostCheck.check_host(from("162.158.1.2", "Host", "panel.example.net:2096", "CF-RAY", "8a1b2c3d4e5f6a7b-MXP", "CF-Connecting-IP", "203.0.113.50")));
            check("from Cloudflare, the name the administrators' passkeys were made for: passes (a server renamed in the DNS only)",
                    HostCheck.check_host(from("162.158.1.2", "Host", "Old-Name.example.net:2096", "CF-RAY", "8a1b2c3d4e5f6a7b-MXP", "CF-Connecting-IP", "203.0.113.50")));
            check("  and no Host at all: refused", !HostCheck.check_host(from("162.158.1.2", "CF-RAY", "8a1b2c3d4e5f6a7b-MXP")));
            check("from loopback, the panel's name: passes",
                    HostCheck.check_host(from("127.0.0.1", "Host", "panel.example.net:2096")));
        } finally {
            WebConfig.useSource(before);
        }
    }

    static void log() throws Exception {
        System.out.println("\n== 3. The sign-in log and fail2ban ==");
        check("a visitor's address: ip=", AuthLog.addressField("198.51.100.7").equals("ip=198.51.100.7"));
        check("loopback: ip= (the jail's ignoreip keeps it out)", AuthLog.addressField("127.0.0.1").equals("ip=127.0.0.1"));
        check("a Cloudflare address: edge=, never ip=", AuthLog.addressField("162.158.1.2").equals("edge=162.158.1.2")
                && AuthLog.addressField("2400:cb00::1").equals("edge=2400:cb00::1"));
        if (!Files.isExecutable(Path.of("/usr/local/bin/fail2ban-regex"))) {
            System.out.println("  (no fail2ban-regex here: the filter is run on the VM)");
            return;
        }
        Path dir = Files.createTempDirectory("forwarded-address-test-");
        try {
            Path filter = dir.resolve("filter.conf"), lines = dir.resolve("auth.log");
            Files.writeString(filter, Fail2ban.filterText());
            String ts = "2026-12-05T10:00:0";
            Files.writeString(lines,
                    ts + "1Z [" + AuthLog.LOGIN_FAILURE + "] " + AuthLog.addressField("198.51.100.7") + " method=passkey\n"
                            + ts + "2Z [" + AuthLog.CSRF_FAILURE + "] " + AuthLog.addressField("162.158.1.2") + "\n"
                            + ts + "3Z [" + AuthLog.CODE_REQUEST_REFUSED + "] " + AuthLog.addressField("2400:cb00::1") + "\n"
                            + ts + "4Z [" + AuthLog.CSRF_FAILURE + "] " + AuthLog.addressField("198.51.100.8") + "\n");
            Process p = new ProcessBuilder("/usr/local/bin/fail2ban-regex", "--print-all-matched", "--print-no-missed", lines.toString(), filter.toString()).redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            p.waitFor();
            Matcher m = Pattern.compile("Lines: (\\d+) lines, \\d+ ignored, (\\d+) matched").matcher(out);
            boolean found = m.find();
            check("fail2ban-regex with the panel's filter: the two visitors' lines counted, the two of Cloudflare's not"
                    + (found ? " (" + m.group(2) + " of " + m.group(1) + ")" : ": " + out.replace('\n', ' ')),
                    found && m.group(1).equals("4") && m.group(2).equals("2") && out.contains("198.51.100.7") && out.contains("198.51.100.8")
                            && !out.contains("162.158.1.2") && !out.contains("2400:cb00::1"));
        } finally {
            new ProcessBuilder("rm", "-rf", dir.toString()).start().waitFor();
        }
    }

    static void page() throws Exception {
        System.out.println("\n== 4. The System page ==");
        JSONObject status = CloudflareRanges.status(null);
        check("the proxies' list has no loopback any more", !status.has("local"));
        String js = Files.readString(Path.of("src/main/resources/assets/system.js"));
        check("  and the page shows none", !js.contains("r.local") && !js.contains("sysPage.proxyLocal"));
    }
}
