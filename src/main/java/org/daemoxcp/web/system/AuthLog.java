package org.daemoxcp.web.system;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/**
 * The log of sign-ins to the panel: one line per attempt, in a file that fail2ban
 * can read.
 *
 * <p>The panel already wrote "Passkey login refused from 1.2.3.4" with its logger, but those
 * lines are no use for defense, for three reasons that together make them unusable:
 * they end up on the terminal if the panel was started by hand (and then there is no
 * file to read), they have the time but <strong>not the date</strong> (the formatter uses {@code %tT}),
 * and they are mixed with all the rest of the log, whose format changes when a
 * message changes. A guard that reads a file like that either finds nothing or counts wrong.
 *
 * <p>Here instead: one file, always the same, always written, with one line per event and a
 * format that is not touched without redoing the filter:
 *
 * <pre>2026-10-17T14:03:21Z [LOGIN_FAILURE] ip=203.0.113.9 method=passkey</pre>
 *
 * <p>The timestamp is in UTC (r13) and includes the date: a file that accumulates for weeks and
 * keeps only the time cannot even be read by hand.
 *
 * <p>An address of Cloudflare's is written {@code edge=}, never {@code ip=} (security review 01/12/2026, F53): fail2ban
 * would block it in pf on every port, cutting that Cloudflare node off from every site.
 *
 * <p><strong>The address is the real one</strong>, the one from {@code getRealIpAddress}, not the one
 * of the TCP connection. Behind Cloudflare they are two different things and the difference is not a
 * detail: by logging the TCP address the guard would end up blocking a Cloudflare node, that
 * is <em>everyone</em>. By logging the real one, instead, the block at the pf level has no
 * effect (that address never talks to the origin) but does no harm, and the line stays
 * useful to understand who was trying. Behind a proxy the real defense goes on the proxy.
 *
 * <p>Writing here must never make a sign-in fail: every error is swallowed, and if the file
 * is not writable (panel started by an ordinary user, during development) this is said
 * only once and the panel stops trying.
 */
public final class AuthLog {

    private static final java.util.logging.Logger LOGGER = java.util.logging.Logger.getLogger(AuthLog.class.getName());

    private AuthLog() {}

    public static final String FILE = "/var/log/" + Product.SLUG + "-auth.log";

    /** The file to write. Variable only so that the tests do not write to /var/log. */
    static Path file = Paths.get(FILE);

    // The events. The fail2ban filter names them one by one: adding one here without
    // adding it there means writing a line that nobody counts.
    /** Credential rejected: passkey, code by email or code from the console. */
    public static final String LOGIN_FAILURE = "LOGIN_FAILURE";
    /** Logged in. */
    public static final String LOGIN_SUCCESS = "LOGIN_SUCCESS";
    /** Code request over the limit: someone is insisting. */
    public static final String CODE_REQUEST_REFUSED = "CODE_REQUEST_REFUSED";
    /** Sign-in page token missing or expired: a request that does not come from the form. */
    public static final String CSRF_FAILURE = "CSRF_FAILURE";

    private static final DateTimeFormatter WHEN =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC);

    /** Trying stops after the first write error: not one warning line per request. */
    private static volatile boolean broken = false;

    /** A rejected attempt. The method is passkey, email or console. */
    public static void failure(String method, String ip) {
        write(LOGIN_FAILURE, ip, "method=" + clean(method));
    }

    /** A successful login. */
    public static void success(String method, String ip, String user) {
        write(LOGIN_SUCCESS, ip, "method=" + clean(method) + " user=" + clean(user));
    }

    /** A code request over the limit. */
    public static void codeRequestRefused(String ip) {
        write(CODE_REQUEST_REFUSED, ip, "");
    }

    /** The sign-in page token was not valid. */
    public static void csrfFailure(String ip) {
        write(CSRF_FAILURE, ip, "");
    }

    /**
     * One line. The format is a contract with the fail2ban filter
     * ({@link Fail2ban}): event in square brackets, then {@code ip=} and the address.
     *
     * <p>Written by the root part (or the panel in one process) only: since stage 6 of PRIVILEGE-SEPARATION.md the
     * sign-in is the root part's. From stage 1b to stage 5 the web part sent its lines over the socket, and a filter of
     * the four sign-in events, meant for those, also dropped the panel's own SETUP and PANEL_START lines: SETUP makes
     * the file exist before fail2ban's jail starts (found reading the code on 27/11/2026: the VM's last PANEL_START was
     * the morning's, before the separation).
     */
    static void write(String event, String ip, String detail) {
        if (broken) return;
        String d = detail == null ? "" : detail.replaceAll("[^A-Za-z0-9=_.@:/ -]", "_");
        if (d.length() > 200) d = d.substring(0, 200);
        String line = WHEN.format(Instant.now()) + " [" + event + "] " + addressField(ip)
                + (d.isEmpty() ? "" : " " + d) + "\n";
        try {
            boolean isNew = !Files.exists(file);
            Path parent = file.getParent();
            if (parent != null && !Files.isDirectory(parent)) Files.createDirectories(parent);
            Files.writeString(file, line, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            // 640: fail2ban runs as root and reads it; nobody else does, because these lines
            // tell who enters the panel and from where.
            if (isNew) try {
                Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r-----"));
            } catch (UnsupportedOperationException ignored) {
                // File system without POSIX permissions: what is there stays.
            }
        } catch (IOException | RuntimeException e) {
            broken = true;
            LOGGER.warning("cannot write " + file + " (" + e.getMessage()
                    + "): fail2ban will see no login attempt");
        }
    }

    /**
     * {@code ip=} and the address, which fail2ban blocks on every port; a Cloudflare address as {@code edge=}, which its
     * filter does not read (security review 01/12/2026, F53). Such an address is never a visitor's to block: it is a
     * Cloudflare node's (the connection's own, when a request came from Cloudflare without saying for whom), or one
     * Cloudflare itself sends from (its Workers), and blocking it in pf would cut that node off from every site.
     */
    static String addressField(String ip) {
        return (TrustedProxy.isTrusted(ip) ? "edge=" : "ip=") + clean(ip);
    }

    /** No newlines and no spaces in the values: one line per event, always. */
    private static String clean(String v) {
        if (v == null || v.isEmpty()) return "-";
        String s = v.replaceAll("[\\s\\[\\]]+", "_");
        return s.length() > 120 ? s.substring(0, 120) : s;
    }

    /** Restores writing after an error (the tests, and the panel trying again). */
    static void retry() { broken = false; }
}
