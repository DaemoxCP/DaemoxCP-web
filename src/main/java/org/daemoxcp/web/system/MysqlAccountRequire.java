package org.daemoxcp.web.system;

import java.util.regex.Pattern;

/**
 * What MySQL asks of each account when it logs in (MYSQL-ACCOUNT-CERTS.md, 19/12/2026, the owner's choice: build
 * something safe whatever the state of things today). Pure: the decision only, written by {@link MysqlAccounts}.
 *
 * <p>{@code REQUIRE X509} checks only who signed the certificate: MySQL took any certificate of the panel's CA for any
 * account, so the panel's own, Debezium's or another site's opened an account with its password. The panel's accounts now
 * require their own certificate, by its subject and by the CA that signed it ({@code REQUIRE SUBJECT ... AND ISSUER}):
 * <ul>
 *   <li>an account a site uses, from this machine or from outside;</li>
 *   <li>an account of this machine ({@code 'localhost'}) with no site;</li>
 *   <li>an account open from outside with no site, while the "require client certificate" switch is on: with it off,
 *       TLS without a certificate ({@code REQUIRE SSL}), the owner's choice of 19/12/2026: with or without a
 *       certificate is the user's to choose.</li>
 * </ul>
 * Without the panel's own CA (one imported with its server certificate) the panel signs nothing: its accounts keep what
 * they had before, {@code X509} for an open one while the switch is on, {@code SSL} otherwise. An account the panel did not
 * make is left as before: an open one {@code X509} or {@code NONE} by the switch, one of this machine untouched.
 */
public final class MysqlAccountRequire {

    private MysqlAccountRequire() {}

    /** A subject or an issuer as the clause quotes it: no quote, no backslash, nothing MySQL would read otherwise. */
    static final Pattern NAME = Pattern.compile("/[A-Za-z0-9 _.,:=/@+-]{1,254}");

    /** Whether one of the panel's accounts must present a certificate of its own. Pure. */
    public static boolean wantsOwnCert(boolean local, String site, boolean requireClient) {
        return site != null || local || requireClient;
    }

    /**
     * The clause for one of the panel's accounts: {@code subject} and {@code issuer} are its certificate's, null when the
     * panel cannot sign one (no CA of its own). IllegalArgumentException for a subject or issuer the clause cannot quote.
     * Pure.
     */
    public static String clause(boolean local, String site, boolean requireClient, String subject, String issuer) {
        if (!wantsOwnCert(local, site, requireClient)) return "REQUIRE SSL";
        if (subject == null || issuer == null) return !local && site == null && requireClient ? "REQUIRE X509" : "REQUIRE SSL";
        return bound(subject, issuer);
    }

    /** {@code REQUIRE SUBJECT '<subject>' AND ISSUER '<issuer>'}, both checked. Pure. */
    public static String bound(String subject, String issuer) {
        if (subject == null || !NAME.matcher(subject).matches()) throw new IllegalArgumentException("not a subject the clause can quote");
        if (issuer == null || !NAME.matcher(issuer).matches()) throw new IllegalArgumentException("not an issuer the clause can quote");
        return "REQUIRE SUBJECT '" + subject + "' AND ISSUER '" + issuer + "'";
    }

    /** For an account the panel did not make: an open one by the switch, one of this machine left alone (null). Pure. */
    public static String clauseForOther(boolean local, boolean requireClient) {
        if (local) return null;
        return requireClient ? "REQUIRE X509" : "REQUIRE NONE";
    }

    /**
     * What an account requires now, from mysql.user's ssl_type, x509_subject and x509_issuer, in the words of
     * {@link #clause}: equal strings mean nothing to change. A cipher or a requirement the panel never writes gives a
     * string no clause equals. Pure.
     */
    public static String current(String sslType, String subject, String issuer, String cipher) {
        String t = sslType == null ? "" : sslType.trim().toUpperCase(java.util.Locale.ROOT);
        String s = subject == null ? "" : subject, i = issuer == null ? "" : issuer, c = cipher == null ? "" : cipher;
        switch (t) {
            case "": return "REQUIRE NONE";
            case "ANY": return "REQUIRE SSL";
            case "X509": return "REQUIRE X509";
            case "SPECIFIED":
                if (!c.isEmpty()) return "REQUIRE (with a cipher)";
                if (!s.isEmpty() && !i.isEmpty()) return "REQUIRE SUBJECT '" + s + "' AND ISSUER '" + i + "'";
                if (!s.isEmpty()) return "REQUIRE SUBJECT '" + s + "'";
                return "REQUIRE ISSUER '" + i + "'";
            default: return "REQUIRE (" + t + ")";
        }
    }

    /** The three requirements without a certificate of its own, in the words of {@link #current}. */
    public static final String NONE = "REQUIRE NONE", SSL = "REQUIRE SSL", X509 = "REQUIRE X509";

    /** Whether a requirement is one of those three, which the way back can write again as they were. Pure. */
    public static boolean plain(String clause) {
        return NONE.equals(clause) || SSL.equals(clause) || X509.equals(clause);
    }

    /**
     * For an account made by hand given back what it had (MysqlBoundAccounts): an open host what the switch says, as for
     * any account the panel did not make; one of this machine what it required before when that is one of the three
     * plain ones, otherwise TLS alone (it was bound by hand to its own subject, whose certificates are now revoked). Pure.
     */
    public static String back(String host, String before, boolean requireClient) {
        if (!localHost(host)) return clauseForOther(false, requireClient);
        return plain(before) ? before : SSL;
    }

    /** Whether a host is this machine's, as the panel gives them ('localhost'; '127.0.0.1' for a connector's). Pure. */
    public static boolean localHost(String host) {
        return "localhost".equals(host) || "127.0.0.1".equals(host);
    }
}
