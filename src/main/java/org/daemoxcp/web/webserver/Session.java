package org.daemoxcp.web.webserver;


import java.time.Instant;

public class Session {
    public String prefix;
    public String code;
    /** The absolute end: the sign-in plus WebSessions.ABSOLUTE_SECONDS; never moved. */
    public Instant expire;
    /** The last request of the administrator's (not a page's own refresh): the idle time counts from here. */
    public Instant lastActivity;
    public String UserAgent;
    public String ip;
    public String csrfToken;  // CSRF protection token
    public String username;   // Username associated with session
    public String passkeyChallenge;  // WebAuthn challenge for passkey registration
    /** When the administrator last confirmed who they are (Access.CONFIRMED operations), or null: never in this session. */
    public Instant reauthenticatedAt;
    /** When the administrator signed in to this session (passkey, email code or console code), or null. */
    public Instant signedInAt;

    public Session() {
        // The cookie's name from WebConfig: in the web part of the separation there is no panel's database to read.
        this.prefix = WebConfig.cookieName();
        // One CSRF token per session, for as long as it lives (rule r14). Until 27/11/2026 thirteen handlers made a new
        // one at every call, reads included: with a page's parallel calls the page kept the last answer's and the root
        // part the last one it made (found in Chrome at stage 6 of PRIVILEGE-SEPARATION.md, when the sessions became the
        // root part's alone). A new session, at the sign-in, has a new one.
        this.csrfToken = SecurityUtils.generateCsrfToken();
    }
}
