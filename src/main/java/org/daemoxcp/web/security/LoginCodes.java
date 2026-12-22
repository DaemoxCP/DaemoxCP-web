package org.daemoxcp.web.security;

import org.json.JSONObject;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.CodeMail;
import org.daemoxcp.web.system.PanelMail;
import org.daemoxcp.web.system.SmtpClient;

import java.net.InetAddress;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.LongSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The one-time codes: sign-in by email, sign-in from the server console, change of the email.
 *
 *  - the code exists only in the message (or on the console): the database holds the HMAC digest;
 *  - it is valid for 10 minutes (15 from the console), five attempts, once only;
 *  - asking for a code for an address that belongs to nobody gives the same answer, in the
 *    same time: sending starts from a separate queue and the responder does not wait for the SMTP server;
 *  - limits against spam: per IP address, per subnet and per recipient. Beyond the limit
 *    the answer stays the same, the message simply is not sent;
 *  - never the code or the email address in the logs.
 */
public final class LoginCodes {

    private LoginCodes() {}

    private static final Logger LOGGER = Logger.getLogger(LoginCodes.class.getName());
    private static final SecureRandom RANDOM = new SecureRandom();

    static final long EMAIL_TTL_S = 600;
    static final long CONSOLE_TTL_S = 900;
    static final long EMAIL_CHANGE_TTL_S = 900;
    static final int MAX_ATTEMPTS = 5;

    static LongSupplier clock = System::currentTimeMillis;

    /** Who sends the emails; the tests replace it. */
    public interface Mailer {
        void send(String to, PanelMail.Message message) throws Exception;
    }

    public static Mailer mailer = (to, message) -> {
        // From WebConfig: the web part of the separation reads no panel's database.
        SmtpClient.Settings smtp = org.daemoxcp.web.webserver.WebConfig.smtp();
        if (smtp.host.isEmpty()) throw new IllegalStateException("SMTP server not configured");
        JSONObject r = SmtpClient.send(smtp, to, message);
        if (!r.optBoolean("success", false)) throw new IllegalStateException("SMTP delivery failed");
    };

    private static final ExecutorService QUEUE = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "login-code-mail");
        t.setDaemon(true);
        return t;
    });

    /**
     * Queued, in the language of whoever asked, as DaemoxCP Mail writes its codes (CodeMail: which panel and server, the
     * code, how long, from where, what to do if you did not ask). {@code ip}: whoever asked, said only where CodeMail
     * says it.
     */
    static void queue(String to, CodeMail.Kind kind, String code, long minutes, String ip) {
        String lang = I18n.current();
        java.time.ZonedDateTime when = java.time.ZonedDateTime.now();
        Runnable job = () -> {
            try {
                mailer.send(to, CodeMail.message(kind, lang, PanelMail.serverName(), code, minutes, ip, when));
            } catch (Exception e) {
                LOGGER.log(Level.WARNING, "Login code email not sent: " + e.getMessage());
            }
        };
        if (synchronousMail) job.run(); else QUEUE.submit(job);
    }

    /** In the tests the sending happens right away, so that it can be checked. */
    public static boolean synchronousMail = false;

    // ===================== Limits =====================

    private static final Map<String, Deque<Long>> HITS = new HashMap<>();

    /** True (and counts the request) if there were fewer than max in the window. */
    static synchronized boolean allow(String key, int max, long windowMs) {
        long now = clock.getAsLong();
        Deque<Long> d = HITS.computeIfAbsent(key, k -> new ArrayDeque<>());
        while (!d.isEmpty() && now - d.peekFirst() >= windowMs) d.pollFirst();
        if (d.size() >= max) return false;
        d.addLast(now);
        if (HITS.size() > 20000) HITS.entrySet().removeIf(e -> e.getValue().isEmpty() || now - e.getValue().peekLast() > 86_400_000L);
        return true;
    }

    static synchronized void resetLimits() { HITS.clear(); }

    /**
     * Who knocks, for the limits "per address": the IPv4 address, or the /64 of an IPv6 one (26/11/2026). Whoever
     * has one IPv6 address has its whole /64 and can take a new one at every attempt: counted one by one, those
     * limits started again at every address. Literal addresses only, never a DNS lookup.
     */
    public static String client(String ip) {
        InetAddress a = org.daemoxcp.web.system.TrustedProxy.address(ip);
        if (a == null) return "?:" + ip;
        return a.getAddress().length == 4 ? "v4:" + a.getHostAddress() : subnet(ip);
    }

    /** The subnet of an address: /24 for IPv4, /64 for IPv6. */
    static String subnet(String ip) {
        try {
            InetAddress literal = org.daemoxcp.web.system.TrustedProxy.address(ip);
            if (literal == null) return "?:" + ip;
            byte[] a = literal.getAddress();
            int keep = a.length == 4 ? 3 : 8;
            StringBuilder b = new StringBuilder(a.length == 4 ? "v4:" : "v6:");
            for (int i = 0; i < keep; i++) b.append(a[i] & 0xff).append('.');
            return b.toString();
        } catch (Exception e) {
            return "?:" + ip;
        }
    }

    private static final long MIN = 60_000L, HOUR = 3_600_000L, DAY = 86_400_000L;

    // ===================== Codes =====================

    static String digits(int n) {
        StringBuilder b = new StringBuilder(n);
        for (int i = 0; i < n; i++) b.append(RANDOM.nextInt(10));
        return b.toString();
    }

    private static Instant in(long seconds) { return Instant.ofEpochMilli(clock.getAsLong()).plusSeconds(seconds); }

    /** Only digits and the right length: everything else does not even reach the comparison. */
    static String clean(String code, int length) {
        if (code == null) return null;
        String c = code.replace(" ", "").replace("-", "");
        return c.matches("[0-9]{" + length + "}") ? c : null;
    }

    // ----- login by email -----

    /** Sends a code if the address belongs to an administrator and the limits allow it. It never says which of the two. */
    public static void requestEmailLogin(String email, String ip) {
        if (!SmtpClient.isValidEmail(email)) return;
        String index = DataCrypto.emailIndex(email);
        // Who asks first, and stop there: a request its own limits refuse never uses up the address's (security review
        // 01/12/2026, F19: with "&" every counter took the hit, and twelve refused requests from three addresses
        // silenced an administrator's sign-in codes for a day).
        boolean ok = allow("email-req-ip:" + client(ip), 5, 15 * MIN)
                && allow("email-req-net:" + subnet(ip), 20, HOUR)
                && allow("email-req-to:" + index, 3, 15 * MIN)
                && allow("email-req-to-day:" + index, 10, DAY);
        if (!ok) {
            LOGGER.info("Login code request over the limit from " + ip);
            org.daemoxcp.web.system.AuthLog.codeRequestRefused(ip);
            return;
        }
        Optional<AuthStore.Admin> admin = AuthStore.adminByEmail(email);
        if (admin.isEmpty()) return;
        String code = digits(6);
        if (!AuthStore.saveCode(AuthStore.CodeFlow.EMAIL_LOGIN, admin.get().id(),
                DataCrypto.codeHash("email_login", admin.get().id(), code), in(EMAIL_TTL_S), null, null)) return;
        queue(admin.get().email(), CodeMail.Kind.LOGIN, code, EMAIL_TTL_S / 60, ip);
    }

    /** The administrator, if the code is right, valid and not used yet. */
    public static Optional<AuthStore.Admin> verifyEmailLogin(String email, String code, String ip) {
        String c = clean(code, 6);
        if (!allow("email-verify-ip:" + client(ip), 10, 15 * MIN) || c == null || !SmtpClient.isValidEmail(email)) return Optional.empty();
        Optional<AuthStore.Admin> admin = AuthStore.adminByEmail(email);
        if (admin.isEmpty()) {
            // The same work as a real comparison, so as not to answer sooner.
            DataCrypto.sameHash(DataCrypto.codeHash("email_login", 0, c), DataCrypto.codeHash("email_login", 0, "000000"));
            return Optional.empty();
        }
        return check(AuthStore.CodeFlow.EMAIL_LOGIN, "email_login", admin.get().id(), c) ? admin : Optional.empty();
    }

    /** Checks the administrator's last valid code: counts the attempt, and if it is right consumes it. */
    private static boolean check(AuthStore.CodeFlow flow, String purpose, long adminId, String code) {
        List<AuthStore.CodeRow> rows = AuthStore.activeCodes(flow, adminId);
        if (rows.isEmpty()) return false;
        AuthStore.CodeRow row = rows.get(0);
        if (row.attempts() >= MAX_ATTEMPTS) return false;
        AuthStore.codeAttempt(flow, row.id());
        return DataCrypto.sameHash(row.codeHash(), DataCrypto.codeHash(purpose, adminId, code))
                && AuthStore.consumeCode(flow, row.id());
    }

    // ----- login from the server console -----

    /**
     * Digits of a console code. Twelve since 01/12/2026, eight before: a wrong code no longer uses up the valid ones
     * (see verifyConsoleCode), so the length alone keeps them from being guessed. With the limits per address and per
     * network, a whole IPv6 /48 tries about 330,000 codes in a code's 15 minutes: one chance in three million against
     * 10^12 codes, where against 10^8 it was one in three hundred.
     */
    public static final int CONSOLE_DIGITS = 12;

    /** A console code as people read it: groups of four digits. */
    public static String grouped(String code) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < code.length(); i += 4) b.append(i == 0 ? "" : " ").append(code, i, Math.min(code.length(), i + 4));
        return b.toString();
    }

    /** A twelve-digit code to sign in without email or passkey: whoever has access to the server generates it. */
    public static String issueConsoleCode(AuthStore.Admin admin) {
        String code = digits(CONSOLE_DIGITS);
        if (!AuthStore.saveCode(AuthStore.CodeFlow.CONSOLE_LOGIN, admin.id(),
                DataCrypto.codeHash("console_login", admin.id(), code), in(CONSOLE_TTL_S), null, null))
            throw new IllegalStateException("Console code not saved");
        return code;
    }

    public static Optional<AuthStore.Admin> verifyConsoleCode(String code, String ip) {
        String c = clean(code, CONSOLE_DIGITS);
        // The tries count against who makes them, by address and by network, never against the codes: until
        // 01/12/2026 a wrong code from anyone used up one attempt of every valid code, and five anonymous requests a
        // minute shut every administrator out of the console sign-in, the first one's included (security review,
        // F65). Twelve digits keep the codes from being guessed (CONSOLE_DIGITS).
        if (!(allow("console-verify-ip:" + client(ip), 10, 15 * MIN) && allow("console-verify-net:" + subnet(ip), 30, HOUR))
                || c == null) return Optional.empty();
        for (AuthStore.CodeRow row : AuthStore.activeCodes(AuthStore.CodeFlow.CONSOLE_LOGIN, -1)) {
            if (row.attempts() >= MAX_ATTEMPTS) continue;
            if (DataCrypto.sameHash(row.codeHash(), DataCrypto.codeHash("console_login", row.adminId(), c))) {
                AuthStore.codeAttempt(AuthStore.CodeFlow.CONSOLE_LOGIN, row.id());
                return AuthStore.consumeCode(AuthStore.CodeFlow.CONSOLE_LOGIN, row.id()) ? AuthStore.adminById(row.adminId()) : Optional.empty();
            }
        }
        return Optional.empty();
    }

    // ----- confirming who you are before a dangerous operation (Access.CONFIRMED) -----

    /**
     * A code to the administrator's own email, to confirm a dangerous operation. False if they have no email or the
     * limits refuse it (the page says so: here there is no address to hide, the session already knows whose it is).
     */
    public static boolean requestStepUp(AuthStore.Admin admin, String ip) {
        if (!admin.hasEmail()) return false;
        boolean ok = allow("stepup-req-ip:" + client(ip), 5, 15 * MIN) && allow("stepup-req-admin:" + admin.id(), 3, 15 * MIN)
                && allow("stepup-req-admin-day:" + admin.id(), 20, DAY);
        if (!ok) {
            LOGGER.info("Confirmation code request over the limit from " + ip);
            return false;
        }
        String code = digits(6);
        if (!AuthStore.saveCode(AuthStore.CodeFlow.STEP_UP_EMAIL, admin.id(),
                DataCrypto.codeHash("step_up", admin.id(), code), in(EMAIL_TTL_S), null, null)) return false;
        queue(admin.email(), CodeMail.Kind.STEP_UP, code, EMAIL_TTL_S / 60, ip);
        return true;
    }

    /** True if the code is that administrator's last confirmation code, valid and not used yet (it is consumed). */
    public static boolean verifyStepUp(AuthStore.Admin admin, String code, String ip) {
        String c = clean(code, 6);
        if (!allow("stepup-verify-ip:" + client(ip), 10, 15 * MIN) || c == null) return false;
        return check(AuthStore.CodeFlow.STEP_UP_EMAIL, "step_up", admin.id(), c);
    }

    /**
     * True if the code is that administrator's last console code (--access-code), valid and not used yet: for whoever
     * has no passkey and does not get the email. Whoever can read it has a root shell on the server.
     */
    public static boolean verifyConsoleStepUp(AuthStore.Admin admin, String code, String ip) {
        String c = clean(code, CONSOLE_DIGITS);
        if (!allow("console-verify-ip:" + client(ip), 10, 15 * MIN) || c == null) return false;
        return check(AuthStore.CodeFlow.CONSOLE_LOGIN, "console_login", admin.id(), c);
    }

    // ----- email change -----

    public enum ChangeResult { SENT, INVALID, TAKEN, LIMIT }

    /** Sends a code to the new address: the email changes only when that code comes back. */
    public static ChangeResult requestEmailChange(AuthStore.Admin admin, String newEmail, String ip) {
        if (!SmtpClient.isValidEmail(newEmail)) return ChangeResult.INVALID;
        // The limits before the answer "taken": that answer says the address is another administrator's sign-in, and
        // without a limit in front it could be asked of any number of addresses (security review 01/12/2026, F52).
        if (!(allow("email-change-ip:" + client(ip), 5, 15 * MIN) && allow("email-change:" + admin.id(), 3, 15 * MIN)))
            return ChangeResult.LIMIT;
        Optional<AuthStore.Admin> owner = AuthStore.adminByEmail(newEmail);
        if (owner.isPresent() && owner.get().id() != admin.id()) return ChangeResult.TAKEN;
        String code = digits(6);
        if (!AuthStore.saveCode(AuthStore.CodeFlow.EMAIL_CHANGE, admin.id(),
                DataCrypto.codeHash("email_change", admin.id(), code), in(EMAIL_CHANGE_TTL_S),
                DataCrypto.encryptSignIn(newEmail), DataCrypto.emailIndex(newEmail)))
            return ChangeResult.LIMIT;
        queue(newEmail, CodeMail.Kind.EMAIL_CHANGE, code, EMAIL_CHANGE_TTL_S / 60, null);
        return ChangeResult.SENT;
    }

    /** True if the code is right: from that moment the sign-in email is the new one. */
    public static boolean confirmEmailChange(AuthStore.Admin admin, String code) {
        String c = clean(code, 6);
        if (c == null) return false;
        List<AuthStore.CodeRow> rows = AuthStore.activeCodes(AuthStore.CodeFlow.EMAIL_CHANGE, admin.id());
        if (rows.isEmpty()) return false;
        AuthStore.CodeRow row = rows.get(0);
        if (!check(AuthStore.CodeFlow.EMAIL_CHANGE, "email_change", admin.id(), c)) return false;
        return AuthStore.setEmail(admin.id(), DataCrypto.decryptSignIn(row.targetEnc()));
    }
}
