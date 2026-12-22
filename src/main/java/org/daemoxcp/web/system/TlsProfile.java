package org.daemoxcp.web.system;

import org.daemoxcp.web.util.Shell;

import java.time.Duration;
import java.util.List;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The TLS settings of every server of nginx on 443 (VHOST-OVERHAUL.md stage 3): Mozilla's "intermediate" profile,
 * guidelines 6.0 (https://ssl-config.mozilla.org/guidelines/6.0.json, now kept by the TLSRef project): TLS 1.2 and 1.3,
 * for TLS 1.2 only ECDHE with AES-GCM or ChaCha20 (no CBC, no suite without forward secrecy, no DHE, which 5.8 removed),
 * the client choosing among them, and the key exchange groups X25519MLKEM768 (post-quantum, hybrid), X25519, P-256 and
 * P-384. TLS 1.3's suites are OpenSSL's own, the three the profile lists. Until then the sites had nginx's old default
 * ({@code HIGH:!aNULL:!MD5}, with the server's order): CBC suites and suites without forward secrecy allowed.
 *
 * <p>The same lines go into the sites' files and into the default server for 443 (DefaultTlsServer), which answers the
 * handshake before nginx knows the name: the two never disagree on what a client is offered. Both are needed: measured
 * on the VM on 05/12/2026 (nginx 1.30.7, OpenSSL 3.5.9), the protocols, the suites and the session tickets are the
 * site's, the key exchange groups the default server's.
 */
public final class TlsProfile {

    private TlsProfile() {}

    public static final String PROTOCOLS = "TLSv1.2 TLSv1.3";
    public static final String CIPHERS = "ECDHE-ECDSA-AES128-GCM-SHA256:ECDHE-RSA-AES128-GCM-SHA256:ECDHE-ECDSA-AES256-GCM-SHA384"
            + ":ECDHE-RSA-AES256-GCM-SHA384:ECDHE-ECDSA-CHACHA20-POLY1305:ECDHE-RSA-CHACHA20-POLY1305";
    /** The groups of the profile: X25519MLKEM768 needs OpenSSL 3.5 or later. */
    public static final String GROUPS = "X25519MLKEM768:X25519:prime256v1:secp384r1";
    /** The same without the post-quantum group, for an nginx built with an OpenSSL before 3.5 (it would refuse the name). */
    public static final String GROUPS_CLASSIC = "X25519:prime256v1:secp384r1";

    private static final Pattern RUNNING = Pattern.compile("running with OpenSSL (\\d+)\\.(\\d+)");
    private static final Pattern BUILT = Pattern.compile("built with OpenSSL (\\d+)\\.(\\d+)");

    /** nginx -V's words; the tests give their own. */
    static Supplier<String> nginxVersion = () -> Shell.run(Duration.ofSeconds(10), "/usr/local/sbin/nginx", "-V").output();

    private static volatile String groups;

    /**
     * The groups nginx's OpenSSL knows: the profile's when it is 3.5 or later ("running with" wins over "built with"
     * when nginx says both), the classic ones otherwise or when nginx does not say (not installed yet). Asked once
     * nginx has answered.
     */
    public static String groups() {
        String g = groups;
        if (g != null) return g;
        String v;
        try {
            v = nginxVersion.get();
        } catch (RuntimeException e) {
            v = "";
        }
        g = groupsFor(v);
        if (v != null && v.contains("with OpenSSL ")) groups = g;
        return g;
    }

    /** The groups for nginx -V's words. Pure. */
    static String groupsFor(String nginxV) {
        if (nginxV == null) return GROUPS_CLASSIC;
        Matcher m = RUNNING.matcher(nginxV);
        if (!m.find()) {
            m = BUILT.matcher(nginxV);
            if (!m.find()) return GROUPS_CLASSIC;
        }
        int major = Integer.parseInt(m.group(1)), minor = Integer.parseInt(m.group(2));
        return major > 3 || (major == 3 && minor >= 5) ? GROUPS : GROUPS_CLASSIC;
    }

    /** For the tests: asked again at the next use. */
    static void forget() {
        groups = null;
    }

    /** The profile's lines, indented as a server block's, each with its newline. Pure. */
    public static List<String> lines(String groups) {
        return List.of(
                "    ssl_protocols " + PROTOCOLS + ";",
                "    ssl_ecdh_curve " + groups + ";",
                "    ssl_ciphers " + CIPHERS + ";",
                "    ssl_prefer_server_ciphers off;");
    }
}
