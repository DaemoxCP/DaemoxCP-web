package org.daemoxcp.web.handlers.vhost;

import com.sun.net.httpserver.HttpExchange;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.webserver.RequestOrigin;

/**
 * The audit lines of the sites' actions (SITES-OUT-OF-ROOT.md stage 6a): who, what, the value of before, whether it
 * succeeded, from where. Never a key nor a certificate's text: its source, names or fingerprint.
 */
public final class SiteAudit {

    private SiteAudit() {}

    /** The largest body the site APIs read (a few fields; a certificate with its chain fits in UpdateVhost's own). */
    public static final int MAX_BODY = 64 * 1024;

    /** The line of an action of this request's administrator: {@code what success=true|false}. */
    public static void line(HttpExchange exchange, String sessionId, String action, String what, boolean success) {
        // A session without a name is written with an empty actor (AuthStore.audit).
        org.daemoxcp.web.security.AuthStore.audit(Main.sessionsManager.getUsername(sessionId), action, what + " success=" + success,
                RequestOrigin.getRealIpAddress(exchange));
    }

    /**
     * A certificate as a line names it: the SHA-256 of its first certificate (the leaf), 16 hexadecimal digits, or "-"
     * when there is none to read. Pure.
     */
    public static String fingerprint(String pem) {
        try {
            byte[] der = org.daemoxcp.web.security.PemTls.certificates(pem).get(0).getEncoded();
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(der)).substring(0, 16);
        } catch (Exception e) {
            return "-";
        }
    }

    /** A value of before or after as a line may hold it: printable ASCII, no space, 120 at most ("-" when empty). Pure. */
    public static String value(String v) {
        if (v == null || v.isEmpty()) return "-";
        String t = v.replaceAll("[^\\x21-\\x7E]", "?");
        return t.length() > 120 ? t.substring(0, 120) + "..." : t;
    }
}
