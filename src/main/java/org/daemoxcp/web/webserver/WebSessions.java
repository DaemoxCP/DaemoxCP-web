package org.daemoxcp.web.webserver;

import java.security.SecureRandom;
import java.util.Collection;
import java.time.Instant;
import java.util.stream.Collectors;

/**
 * The panel's sessions, kept by the root part (stage 6 of PRIVILEGE-SEPARATION.md): in memory, gone with the process.
 *
 * <p>A session ends after {@link #IDLE_SECONDS} without a request of the administrator's, and in any case
 * {@link #ABSOLUTE_SECONDS} after the sign-in (rule r14), as in DaemoxCP Mail (MAIL-PARITY.md stage 6, mail #289 and
 * #378). Until 18/12/2026 the cookie lived one hour from the sign-in whatever the administrator did (Max-Age=3600: the
 * work cut off after an hour), while on the server every request pushed the end 20 minutes on, the refreshes a page
 * does by itself included: the Kafka page, left open, kept its session for as long as the cookie lasted. Now the cookie
 * is a browser-session cookie and the server alone decides; a request marked with {@link #BACKGROUND_HEADER} (a page's
 * own refresh, the following of a job) finds the session without moving its last activity.
 */
public class WebSessions {
    Collection<Session> sessions;
    /** Without a request of the administrator's for this long, the session ends (r14; the page warns two minutes before). */
    public static final long IDLE_SECONDS = 30 * 60;
    /** However active, a session ends this long after the sign-in (r14: an administrator's session, shorter than a day). */
    public static final long ABSOLUTE_SECONDS = 12 * 3600;
    /**
     * A request the page makes by itself (panelRepeat and panelLater in panel.js) carries this header with the value 1:
     * it is not the administrator, so it does not move the last activity. It can only shorten a session, never lengthen
     * it: whoever sends it gives up the activity of that request.
     */
    public static final String BACKGROUND_HEADER = "X-Panel-Background";
    /**
     * The 401 of a request without a session carries this header with the value "ended" (ENDED): the page goes to the
     * sign-in, which says why (panel.js), instead of filling up with errors. The panel's restart ends every session too:
     * they are kept in memory.
     */
    public static final String ENDED_HEADER = "X-Panel-Session";
    public static final String ENDED = "ended";

    public WebSessions() {
        this.sessions = new java.util.concurrent.CopyOnWriteArrayList<>();
    }

    public String create_value_session() {
        final String CHAR_POOL = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
        SecureRandom random = new SecureRandom();

        return random.ints(1024, 0, CHAR_POOL.length())
                .mapToObj(CHAR_POOL::charAt)
                .map(Object::toString)
                .collect(Collectors.joining());
    }

    public Object[] Add_Session(String UserAgent, String ip) {
        // The sessions live as long as the process that keeps them (the root part of a separated panel, since stage 6):
        // the expired ones go here, at every new one.
        removeExpiredSessions();
        Session sess = new Session();
        sess.code = create_value_session();
        Instant now = Instant.now();
        sess.expire = now.plusSeconds(ABSOLUTE_SECONDS);
        sess.lastActivity = now;
        sess.UserAgent = UserAgent;
        sess.ip = ip;
        this.sessions.add(sess);

        Object[] values = new Object[2];
        values[0] = sess.prefix;
        values[1] = sess.code;
        return values;
    }

    public Object[] Get_Session(String session_name) {
        for (Session session : sessions) {
            if (session.code.equals(session_name)) {
                    // Session is valid
                    Object[] sessionData = new Object[2];
                    sessionData[0] = session.prefix;
                    sessionData[1] = session.code;
                    return sessionData;
            }
        }
        // Session not found
        return null;
    }

    public void deleteCookie(String cookie_name) {
        sessions.removeIf(session -> session.code.equals(cookie_name));
    }

    /**
     * Closes every session of an administrator: when the administrator is removed, whoever was
     * in under that name is logged out at the next request instead of staying until expiry.
     */
    public int removeSessionsOf(String username) {
        if (username == null) return 0;
        int before = sessions.size();
        sessions.removeIf(session -> username.equals(session.username));
        return before - sessions.size();
    }

    /**
     * Whether this request counts as the administrator's: false when it carries {@link #BACKGROUND_HEADER} with 1 (a
     * page's own refresh). Any other value, or none, is activity.
     */
    public static boolean activity(com.sun.net.httpserver.HttpExchange exchange) {
        return exchange == null || !"1".equals(exchange.getRequestHeaders().getFirst(BACKGROUND_HEADER));
    }

    /** Whether a session is still there at {@code now}: before its absolute end and within its idle time. */
    static boolean alive(Session session, Instant now) {
        Instant last = session.lastActivity == null ? Instant.EPOCH : session.lastActivity;
        return now.isBefore(session.expire) && now.isBefore(last.plusSeconds(IDLE_SECONDS));
    }

    /**
     * True if the session exists, has not expired (its absolute end, its idle time) and comes from the same browser (its
     * user agent). It does not move the last activity: {@link #recordActivity} does, for a request of the administrator's.
     *
     * <p>Not tied to the client's address any more (26/11/2026, rule r14: no hard binding to the IP, the change is
     * recorded). An IPv6 privacy address changes every few hours, and through Cloudflare a browser can come over IPv4
     * on one connection and IPv6 on the next (Happy Eyeballs): the administrator was logged out in the middle of the
     * work. The new address is kept and the change goes to the log, without the addresses (r19).
     */
    public boolean checkExistingSession(String sessionCode,String User_agent, String ip) {
        if (sessionCode == null || sessionCode.isEmpty()) {
            return false;
        }

        for (Session session : sessions) {
            if (session.code.equals(sessionCode)) {
                boolean isValid = alive(session, Instant.now());
                boolean uaMatch = session.UserAgent.equals(User_agent);
                if (isValid && uaMatch && ip != null && !ip.equals(session.ip)) {
                    boolean family = (ip.indexOf(':') >= 0) != (session.ip != null && session.ip.indexOf(':') >= 0);
                    java.util.logging.Logger.getLogger(WebSessions.class.getName()).info("[WebSessions] the session of "
                            + (session.username == null ? "a sign-in" : session.username) + " goes on from another address" + (family ? " (the other IP family)" : ""));
                    session.ip = ip;
                }
                return isValid && uaMatch;
            }
        }
        return false;
    }

    public void removeExpiredSessions() {
        Instant now = Instant.now();
        sessions.removeIf(session -> !alive(session, now));
    }

    /**
     * A request of the administrator's on this session: its last activity is now (the idle time starts again). The
     * absolute end does not move. A session already ended stays ended: its time is not given back.
     */
    public void recordActivity(String sessionCode) {
        if (sessionCode == null || sessionCode.isEmpty()) return;
        Instant now = Instant.now();
        for (Session session : sessions) {
            if (session.code.equals(sessionCode)) {
                if (alive(session, now)) session.lastActivity = now;
                break;
            }
        }
    }

    /**
     * Gets the CSRF token for a given session.
     * @param sessionCode The session code
     * @return The CSRF token or null if session not found
     */
    public String getCsrfToken(String sessionCode) {
        if (sessionCode == null || sessionCode.isEmpty()) {
            return null;
        }
        for (Session session : sessions) {
            if (session.code.equals(sessionCode)) {
                return session.csrfToken;
            }
        }
        return null;
    }

    /**
     * Validates CSRF token for a given session.
     * @param sessionCode The session code
     * @param csrfToken The CSRF token to validate
     * @return true if valid, false otherwise
     */
    public boolean validateCsrfToken(String sessionCode, String csrfToken) {
        String expectedToken = getCsrfToken(sessionCode);
        return SecurityUtils.validateCsrfToken(expectedToken, csrfToken);
    }

    /**
     * Gets the username associated with a session.
     * @param sessionCode The session code
     * @return The username or null if session not found
     */
    public String getUsername(String sessionCode) {
        if (sessionCode == null || sessionCode.isEmpty()) {
            return null;
        }
        for (Session session : sessions) {
            if (session.code.equals(sessionCode)) {
                return session.username;
            }
        }
        return null;
    }

    /**
     * Sets the username for a session.
     * @param sessionCode The session code
     * @param username The username to set
     */
    public void setUsername(String sessionCode, String username) {
        if (sessionCode == null || sessionCode.isEmpty()) {
            return;
        }
        for (Session session : sessions) {
            if (session.code.equals(sessionCode)) {
                session.username = username;
                session.signedInAt = Instant.now();
                break;
            }
        }
    }

    /**
     * Gets the passkey challenge for a session (used during WebAuthn registration).
     * @param sessionCode The session code
     * @return The challenge or null if not set
     */
    public String getPasskeyChallenge(String sessionCode) {
        if (sessionCode == null || sessionCode.isEmpty()) {
            return null;
        }
        for (Session session : sessions) {
            if (session.code.equals(sessionCode)) {
                return session.passkeyChallenge;
            }
        }
        return null;
    }

    /**
     * Sets the passkey challenge for a session (used during WebAuthn registration).
     * @param sessionCode The session code
     * @param challenge The challenge to set
     */
    public void setPasskeyChallenge(String sessionCode, String challenge) {
        if (sessionCode == null || sessionCode.isEmpty()) {
            return;
        }
        for (Session session : sessions) {
            if (session.code.equals(sessionCode)) {
                session.passkeyChallenge = challenge;
                break;
            }
        }
    }

    /** True if this session's administrator confirmed who they are within the given seconds (Access.CONFIRMED). */
    public boolean reauthenticatedWithin(String sessionCode, long seconds) {
        if (sessionCode == null || sessionCode.isEmpty()) return false;
        for (Session session : sessions) {
            if (session.code.equals(sessionCode)) {
                Instant at = session.reauthenticatedAt;
                return at != null && at.isAfter(Instant.now().minusSeconds(seconds));
            }
        }
        return false;
    }

    /**
     * True if this session's administrator signed in within the given seconds: the sign-in proved who they are as a
     * confirmation does, and stands for one only where Access.confirmingChanges says so (the account's own sign-in
     * methods: the first passkey right after the first sign-in, with nothing else yet to confirm with).
     */
    public boolean signedInWithin(String sessionCode, long seconds) {
        if (sessionCode == null || sessionCode.isEmpty()) return false;
        for (Session session : sessions) {
            if (session.code.equals(sessionCode)) {
                Instant at = session.signedInAt;
                return at != null && at.isAfter(Instant.now().minusSeconds(seconds));
            }
        }
        return false;
    }

    /** Records that this session's administrator has just confirmed who they are (passkey or code). */
    public void markReauthenticated(String sessionCode) {
        if (sessionCode == null || sessionCode.isEmpty()) return;
        for (Session session : sessions) {
            if (session.code.equals(sessionCode)) {
                session.reauthenticatedAt = Instant.now();
                return;
            }
        }
    }

    /**
     * Clears the passkey challenge for a session (after registration is complete).
     * @param sessionCode The session code
     */
    public void clearPasskeyChallenge(String sessionCode) {
        setPasskeyChallenge(sessionCode, null);
    }
}