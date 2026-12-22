package org.daemoxcp.web.webserver;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import org.daemoxcp.web.i18n.I18n;
import org.json.JSONObject;

/**
 * What every answer of the panel carries: the security headers with the strict policy, and the JSON of an error in
 * the requester's language.
 *
 * <p>Split out of {@link SSLWebServer} (CLASS-SPLIT.md, stage 3).
 */
public final class Responses {

    private Responses() {}


    // ============== SECURITY HEADERS ==============
    /**
     * The panel's Content-Security-Policy, on every answer (addSecurityHeaders): scripts and styles only from the
     * panel's files, none written in a page (r15: never 'unsafe-inline'), since every page lives as files of its own
     * (Pages, CLASS-SPLIT.md stage 2). A name not escaped by mistake cannot become code: the browser refuses an inline
     * script, an event attribute (onclick) and a style attribute. No plugin, no other base, forms only to the panel.
     */
    public static final String STRICT_CSP = "default-src 'self'; script-src 'self'; style-src 'self'; font-src 'self' data:; "
            + "img-src 'self' data:; connect-src 'self'; object-src 'none'; base-uri 'none'; form-action 'self'; "
            + "frame-ancestors 'none'";

    /**
     * Adds security headers to HTTP response.
     */
    public static void addSecurityHeaders(HttpExchange exchange) {
        Headers headers = exchange.getResponseHeaders();
        // Prevent MIME type sniffing
        headers.set("X-Content-Type-Options", "nosniff");
        // Prevent clickjacking
        headers.set("X-Frame-Options", "DENY");
        // "0": the browsers' XSS auditor is gone (Chrome 78, Edge, Safari), and where it was left "1; mode=block"
        // could be used to tell what a page holds by blocking a part of it (OWASP Secure Headers). The defence is
        // the Content-Security-Policy below, without 'unsafe-inline'.
        headers.set("X-XSS-Protection", "0");
        // Content Security Policy: the strict one (STRICT_CSP), the only one. Bootstrap, Font Awesome and CodeMirror
        // come from the jar (/vendor/, /fa/, /cm/), the pages' scripts and styles from /assets/: nothing from another
        // domain, nothing written in a page (CLASS-SPLIT.md stage 2 moved the last ones to files).
        headers.set("Content-Security-Policy", STRICT_CSP);
        // HSTS: from here on this name can only be reached over HTTPS, for one year.
        //
        // NO "preload". That token is inert until the domain is submitted to
        // hstspreload.org, so serving it without having submitted the domain is a public
        // statement that is not kept; and if one day someone submitted the domain because
        // they saw the token already there, the rule would end up inside the browsers'
        // binary, where removing it takes months.
        //
        // includeSubDomains is safe while the panel's name (panel.example.net) is not an
        // ancestor of any of the managed sites (they are on other domains: example.com,
        // example.org...). If the panel were served from the apex of a domain under which
        // sites live, this part would have to be removed.
        //
        // HSTS applies per NAME and not per port (RFC 6797 sec. 8.1): served from 2096 it
        // applies to that name everywhere.
        headers.set("Strict-Transport-Security", "max-age=31536000; includeSubDomains");
        // Referrer Policy
        headers.set("Referrer-Policy", "strict-origin-when-cross-origin");
        // Permissions Policy
        headers.set("Permissions-Policy", "geolocation=(), microphone=(), camera=()");
        // Cache control for sensitive pages
        headers.set("Cache-Control", "no-store, no-cache, must-revalidate, private");
        headers.set("Pragma", "no-cache");
    }

    /** A JSON error response, with the message in the requester's language (I18n.tr). */
    public static String jsonError(String key) {
        return new JSONObject().put("success", false).put("error", I18n.tr(key)).toString();
    }
}
