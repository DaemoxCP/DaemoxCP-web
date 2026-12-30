package org.daemoxcp.web.system;

import org.daemoxcp.web.util.FileText;

import org.json.JSONObject;

import java.security.cert.X509Certificate;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;

/**
 * What the databases page says of each account's certificate (MYSQL-ACCOUNT-CERTS.md 3.6, 19/12/2026): what MySQL
 * requires of the account, read as root, against the account's own subject and the panel's CA, and when the panel's
 * copy ends; for an account a site uses, where its files are in the site's folder. The list is the work part's, which
 * can read none of that (its user reads no certificate and runs no openssl, measured on the bench on 19/12/2026: the
 * list answered 500): it asks root with the operation {@code mysql_account_certs} (WorkOps), and root answers with the
 * states and the end dates only ({@link #read}), never a certificate or a key.
 *
 * <p>The states: {@code own} (its own certificate, bound by subject and CA), {@code ending} (the same, less than 60 days
 * left: the panel makes it again at the next start, so one still shown failed), {@code ended}, {@code missing} (bound,
 * but the panel's copy is not there), {@code tls} (TLS without a certificate of its own: an open account with no site
 * while the MySQL page's switch is off), {@code any} (any certificate of the CA, X509), {@code none} (no TLS required),
 * {@code outside} (a requirement the panel never writes, set outside it), {@code unknown} (MySQL did not answer).
 */
public final class MysqlAccountState {

    private static final java.util.logging.Logger LOGGER = java.util.logging.Logger.getLogger(MysqlAccountState.class.getName());

    private MysqlAccountState() {}

    /** The days left under which the page says the certificate ends soon: the panel makes it again 60 days before. */
    static final long SOON_DAYS = MysqlAccountCert.RENEW_BEFORE.toDays();
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneOffset.UTC);

    /**
     * The certificate's state of one account: {@code current} is what MySQL requires now
     * ({@link MysqlAccountRequire#current}, null when not read), {@code caSubject} the panel's CA's subject (null
     * without one), {@code copy} the panel's copy (null when there is none). Pure.
     */
    public static JSONObject of(String user, String current, String caSubject, X509Certificate copy, Instant now) {
        JSONObject o = new JSONObject();
        if (current == null) return o.put("state", "unknown");
        String own = null;
        try {
            if (caSubject != null) own = MysqlAccountRequire.bound(MysqlAccountCert.subject(user), caSubject);
        } catch (IllegalArgumentException e) {
            own = null;
        }
        if (own != null && own.equals(current)) {
            if (copy == null) return o.put("state", "missing");
            Instant end = copy.getNotAfter().toInstant();
            long days = Duration.between(now, end).toDays();
            o.put("until", DAY.format(end)).put("daysLeft", Math.max(days, 0));
            if (!end.isAfter(now)) return o.put("state", "ended");
            return o.put("state", days < SOON_DAYS ? "ending" : "own");
        }
        return switch (current) {
            case MysqlAccountRequire.SSL -> o.put("state", "tls");
            case MysqlAccountRequire.X509 -> o.put("state", "any");
            case MysqlAccountRequire.NONE -> o.put("state", "none");
            default -> o.put("state", "outside");
        };
    }

    /**
     * Where a site's account's files are, as the site's PHP sees them (the folder is mounted at the same path in its
     * jail, read-only): the certificate with its key, and the CA's copy; host and port of this machine's MySQL. Pure.
     */
    public static JSONObject connect(String site, String user, int port) {
        return new JSONObject().put("host", "127.0.0.1").put("port", port)
                .put("certFile", SiteMysqlTls.copy(site, user).toString()).put("caFile", SiteMysqlTls.ca(site).toString());
    }

    /** What MySQL requires of each of these users now, as root ({@link MysqlAccountRequire#current}); the first host's. */
    static Map<String, String> required(Connection root, List<String> users) throws SQLException {
        Map<String, String> out = new HashMap<>();
        java.util.Set<String> wanted = new java.util.HashSet<>(users);
        for (MysqlAccounts.Account a : MysqlAccounts.accounts(root)) {
            if (wanted.contains(a.user())) out.putIfAbsent(a.user(), MysqlAccountRequire.current(a.sslType(), a.subject(), a.issuer(), a.cipher()));
        }
        return out;
    }

    /** MySQL's port, as root; my.cnf's when MySQL does not say. */
    static int port(Connection root) {
        try (PreparedStatement p = root.prepareStatement("SELECT @@port"); ResultSet rs = p.executeQuery()) {
            int port = rs.next() ? rs.getInt(1) : 0;
            if (port > 0 && port < 65536) return port;
        } catch (SQLException e) {
            // my.cnf's below
        }
        return cnfPort();
    }

    /** The port my.cnf gives MySQL (MysqlListen), 3306 when it gives none or cannot be read. */
    static int cnfPort() {
        try {
            return MysqlListen.port(FileText.read(MysqlListen.myCnf));
        } catch (java.io.IOException | RuntimeException e) {
            return 3306;
        }
    }

    /** The panel's copy of an account's certificate, its block alone, never through a link; null when there is none. */
    static X509Certificate copy(String user) {
        return org.daemoxcp.web.security.SafeNames.mysqlUser(user) ? MysqlAccountCert.certificate(MysqlAccountCert.client(user)) : null;
    }

    /**
     * Root's answer to the list (the operation {@code mysql_account_certs}): {@code {"certs": {user: state}, "port": n}},
     * each state as {@link #of} gives it, for names of the panel's form. Without an answer from MySQL every state is
     * {@code unknown} and the port is my.cnf's. Root only: it reads the CA, the copies and mysql.user.
     */
    public static JSONObject read(List<String> users) {
        Map<String, String> req = null;
        int port;
        try (Connection c = org.daemoxcp.web.db.MysqlLocal.root(org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword(), "mysql")) {
            req = required(c, users);
            port = port(c);
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "MySQL's accounts not read for the databases list", e);
            port = cnfPort();
        }
        String caSubject = MysqlAccountCert.caSubject();
        Instant now = Instant.now();
        JSONObject certs = new JSONObject();
        for (String u : users) {
            if (!org.daemoxcp.web.security.SafeNames.mysqlUser(u)) continue;
            certs.put(u, of(u, req == null ? null : req.get(u), caSubject, copy(u), now));
        }
        return new JSONObject().put("certs", certs).put("port", port);
    }

    /** How the operation reads: {@link #read}; the tests answer without a MySQL. */
    static volatile java.util.function.Function<List<String>, JSONObject> reader = MysqlAccountState::read;

    /** The most accounts one list asks about: more is not a list of the panel's. */
    public static final int MAX_ACCOUNTS = 10000;
}
