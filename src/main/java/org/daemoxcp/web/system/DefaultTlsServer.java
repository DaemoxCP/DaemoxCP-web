package org.daemoxcp.web.system;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;

/**
 * Port 443 answers only for the names of the sites (28/11/2026, security review, group C).
 *
 * <p>Without a server marked default for 443, nginx's first virtual host answers every name it is asked for ("the
 * first server ... will be the default", ngx_http_core_module, listen), and gives its certificate to whoever connects
 * to the server's address: a scan of the address learns a site's name, and a name pointed at the server by someone
 * else shows that site. A default server with {@code ssl_reject_handshake on} (ngx_http_ssl_module, nginx 1.19.4 and
 * later) ends the TLS handshake for any other name, with no certificate shown.
 *
 * <p>It carries the sites' TLS profile too (TlsProfile, VHOST-OVERHAUL.md stage 3), and needs it: measured on the VM on
 * 05/12/2026 (nginx 1.30.7, OpenSSL 3.5.9), with a name of a site nginx takes the site's protocols, suites and session
 * tickets, but the key exchange groups of the default server. Without the profile here, a site's TLS 1.3 took secp521r1
 * and the finite field groups, whatever its own ssl_ecdh_curve said.
 *
 * <p>Written in the panel's own include folder of nginx's http block (daemoxcp-http.d), checked with nginx -t, removed
 * again if it does not pass, then nginx reloaded; at every start and after NGINX's installation.
 */
public final class DefaultTlsServer {

    private static final Logger LOGGER = Logger.getLogger(DefaultTlsServer.class.getName());

    private DefaultTlsServer() {}

    static Path dir = Path.of(HttpRedirect.DIR);
    static final String FILE = "default-443.conf";

    /** The server: IPv4, and IPv6 when the kernel has it (as the sites listen), with the sites' TLS profile. Pure. */
    static String text(boolean ipv6, String groups) {
        List<String> l = new ArrayList<>(List.of(
                "# Written by DaemoxCP Web: a name that is no site's gets neither a certificate nor a site.",
                "server {",
                "    listen 443 ssl default_server;"));
        if (ipv6) l.add("    listen [::]:443 ssl default_server;");
        l.add("    ssl_reject_handshake on;");
        l.add("    # The sites' TLS profile: this server meets the handshake before nginx knows the name");
        l.addAll(TlsProfile.lines(groups));
        l.add("}");
        return String.join("\n", l) + "\n";
    }

    /** At every start and after NGINX's installation, as root. */
    public static void ensureAtBoot() {
        try {
            String result = apply();
            if (result != null) LOGGER.info("[DefaultTlsServer] " + result);
        } catch (Throwable t) {
            LOGGER.warning("[DefaultTlsServer] not applied: " + t.getMessage());
        }
    }

    /** What happened, or null if there was nothing to do. */
    static synchronized String apply() throws IOException {
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return null;
        not = null;
        boolean drawn = Redrawn.tend(file());
        if (not != null) return "LEFT: a name that is no site's has no server of its own on 443: " + not;
        return drawn ? "DONE: a name that is no site's gets no certificate on 443, nginx reloaded" : null;
    }

    /** Why nginx refused the last text shown to it here; null when it took it. */
    private static String not;

    static Redrawn.File file() {
        return new Redrawn.File("other-names", dir.resolve(FILE), () -> text(VhostIpv6.available(), TlsProfile.groups()), text -> (not = NginxFile.put(dir.resolve(FILE), text)) == null);
    }
}
