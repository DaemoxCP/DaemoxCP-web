package org.daemoxcp.web.webserver;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * The sessions as the work part sees them (29/11/2026, stage 1 of ROOT-REDUCTION.md): it keeps none. The root part
 * checked the browser's session before forwarding the request, and sent who signed in with it (WorkChannel); the
 * handlers' own checks (a session, the CSRF token in the body, the administrator's name) answer from that, for the
 * request being served on this thread, and from nothing else. Whatever would make or change a session is refused: only
 * the root part signs in.
 */
public final class ForwardedSessions extends WebSessions {

    /** Who signed in, for the request this thread is serving (WorkChannel sets and clears it). */
    static final ThreadLocal<SessionView.Info> CURRENT = new ThreadLocal<>();

    @Override
    public boolean checkExistingSession(String sessionCode, String userAgent, String ip) {
        return CURRENT.get() != null;
    }

    @Override
    public String getCsrfToken(String sessionCode) {
        SessionView.Info i = CURRENT.get();
        return i == null || i.csrf() == null || i.csrf().isEmpty() ? null : i.csrf();
    }

    @Override
    public boolean validateCsrfToken(String sessionCode, String csrfToken) {
        String want = getCsrfToken(sessionCode);
        return want != null && csrfToken != null
                && MessageDigest.isEqual(want.getBytes(StandardCharsets.UTF_8), csrfToken.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public String getUsername(String sessionCode) {
        SessionView.Info i = CURRENT.get();
        return i == null ? null : i.admin();
    }

    /** The root part recorded the activity, or not, when it checked the session. */
    @Override
    public void recordActivity(String sessionCode) {}

    @Override
    public boolean reauthenticatedWithin(String sessionCode, long seconds) {
        SessionView.Info i = CURRENT.get();
        return i != null && i.confirmed();
    }

    @Override
    public boolean signedInWithin(String sessionCode, long seconds) {
        SessionView.Info i = CURRENT.get();
        return i != null && i.fresh();
    }

    @Override public Object[] Add_Session(String userAgent, String ip) { throw refused(); }
    @Override public Object[] Get_Session(String sessionName) { throw refused(); }
    @Override public int removeSessionsOf(String username) { throw refused(); }
    @Override public void setUsername(String sessionCode, String username) { throw refused(); }
    @Override public void markReauthenticated(String sessionCode) { throw refused(); }
    @Override public void setPasskeyChallenge(String sessionCode, String challenge) { throw refused(); }
    @Override public String getPasskeyChallenge(String sessionCode) { throw refused(); }
    @Override public void clearPasskeyChallenge(String sessionCode) { throw refused(); }

    private static UnsupportedOperationException refused() {
        return new UnsupportedOperationException("the work part keeps no session: only the root part signs in");
    }
}
