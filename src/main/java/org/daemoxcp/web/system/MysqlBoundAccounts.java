package org.daemoxcp.web.system;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;

/**
 * The MySQL accounts made by hand, outside the panel, bound to a certificate of their own on the owner's request
 * (MYSQL-ACCOUNT-CERTS.md 3.1, stage 5, 19/12/2026). Root only.
 *
 * <p>An account the panel did not make keeps what it had: an open one {@code X509} or {@code NONE} by the switch, one of
 * this machine untouched. {@code X509} lets in any certificate of the panel's CA with the account's password: a site's
 * copy, Debezium's, another account's. Bound, the account requires its own subject and the panel's CA
 * ({@code REQUIRE SUBJECT ... AND ISSUER}) on every host, whatever the switch, and the certificate for its client is made
 * at that moment and given once, in a ZIP, as the SSL page's certificates for outside: the panel keeps no key of it and
 * no copy (nothing of the panel's uses the account). More certificates for outside can be made for it afterwards
 * (a second client, the one before ending), each revocable from the list.
 *
 * <p>What each host required before is kept with it (the root part's database, {@code mysql_bound_accounts}), so the
 * way back gives it back: unbound, its certificates for outside are revoked first, then an open host goes back to what
 * the switch says and a host of this machine to what it had ({@code NONE}, {@code SSL} or {@code X509}; one already
 * bound by hand to its own subject, {@code SSL}). An account with a requirement of someone's own choice (a subject, an
 * issuer, a cipher) is not bound: the way back could not write it again. At every start ({@link MysqlAccounts#applyAll}) a bound account is written as bound; one gone from
 * MySQL is unbound and its certificates revoked, so an account made again with its name would not take them.
 */
public final class MysqlBoundAccounts {

    private static final Logger LOGGER = Logger.getLogger(MysqlBoundAccounts.class.getName());

    private MysqlBoundAccounts() {}

    /** The bound accounts and what each host required before (host to clause, as JSON); null when not read. */
    static volatile java.util.function.Supplier<Map<String, String>> store = () ->
            org.daemoxcp.web.Main.dbManager == null ? null : org.daemoxcp.web.Main.dbManager.boundAccounts();
    /**
     * Writes and removes a bound account's row, and keeps the record of a certificate made for it (the SSL page's list,
     * from which it is revoked, and where the way back finds it): the tests keep them in memory.
     */
    interface Writer {
        boolean bind(String user, String previous);
        boolean unbind(String user);
        boolean keep(String user, MysqlAccountCert.Outside made);
    }
    static volatile Writer writer = new Writer() {
        public boolean bind(String user, String previous) { return org.daemoxcp.web.Main.dbManager.bindAccount(user, previous); }
        public boolean unbind(String user) { return org.daemoxcp.web.Main.dbManager.unbindAccount(user); }
        public boolean keep(String user, MysqlAccountCert.Outside made) {
            java.security.cert.X509Certificate c = made.certificate();
            java.text.SimpleDateFormat fmt = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
            fmt.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
            // The certificate and its details only, as the SSL page's certificates for outside: never the key.
            return org.daemoxcp.web.Main.dbManager.insertClientCert(user, "", "", "", "", c.getSubjectX500Principal().getName(),
                    c.getIssuerX500Principal().getName(), c.getSerialNumber().toString(), fmt.format(c.getNotBefore()),
                    fmt.format(c.getNotAfter()), made.certPem(), "", made.caPem());
        }
    };

    /** Called after each host is written by a bind: a test fails one half way. */
    static volatile java.util.function.Consumer<String> afterHost = host -> {};

    /** Why an account cannot be bound or unbound: the page says it in its language (server.mysqlSsl.bound.*). */
    public static final class Refused extends Exception {
        public final String reason;
        public Refused(String reason) {
            super(reason);
            this.reason = reason;
        }
    }

    /** The bound accounts' names; null when the list could not be read. */
    public static Set<String> names() {
        Map<String, String> m = store.get();
        return m == null ? null : Set.copyOf(m.keySet());
    }

    /**
     * MySQL's accounts the panel did not make, by name, for the SSL page: their hosts, what they require, whether they
     * are bound, and why one cannot be (null when it can). Root, with MySQL's root connection. Null when the panel's list
     * or the bound list could not be read (an account of the panel would otherwise be taken for one made by hand).
     */
    public static JSONArray list(Connection root) throws SQLException {
        Map<String, String> ours = MysqlAccounts.panel.get();
        Map<String, String> bound = store.get();
        if (ours == null || bound == null) return null;
        Map<String, List<MysqlAccounts.Account>> byUser = new LinkedHashMap<>();
        for (MysqlAccounts.Account a : MysqlAccounts.accounts(root)) {
            if (ours.containsKey(a.user())) continue;
            if ("127.0.0.1".equals(a.host()) && DebeziumUser.isOwn(a.user())) continue;
            byUser.computeIfAbsent(a.user(), k -> new ArrayList<>()).add(a);
        }
        String caSubject = MysqlAccountCert.caSubject();
        JSONArray out = new JSONArray();
        for (Map.Entry<String, List<MysqlAccounts.Account>> e : byUser.entrySet()) {
            String user = e.getKey();
            JSONArray hosts = new JSONArray();
            String state = null;
            for (MysqlAccounts.Account a : e.getValue()) {
                String now = MysqlAccountRequire.current(a.sslType(), a.subject(), a.issuer(), a.cipher());
                String s = MysqlAccountState.of(user, now, caSubject, null, java.time.Instant.now()).optString("state");
                // Bound with no copy: as the rule wants for an account made by hand.
                if ("missing".equals(s)) s = "own";
                hosts.put(new JSONObject().put("host", String.valueOf(a.host())).put("state", s));
                state = state == null || state.equals(s) ? s : "mixed";
            }
            out.put(new JSONObject().put("user", user).put("hosts", hosts).put("state", state).put("bound", bound.containsKey(user))
                    .put("why", bound.containsKey(user) ? JSONObject.NULL : whyNot(user, e.getValue())));
        }
        return out;
    }

    /**
     * Why this account made by hand cannot be bound, or null: a name or a host the panel cannot write, a connector logging
     * in with it, no CA of the panel's, or a requirement set by hand that is not one the way back can write again (a
     * subject, an issuer or a cipher of someone's choice). Pure but for the panel's CA.
     */
    static Object whyNot(String user, List<MysqlAccounts.Account> hosts) {
        if (!org.daemoxcp.web.security.SafeNames.mysqlUser(user)) return "name";
        for (MysqlAccounts.Account a : hosts) if (a.host() == null || !MysqlAccounts.HOST.matcher(a.host()).matches()) return "host";
        if (MysqlAccounts.connectorsUse.contains(user)) return "connector";
        String caSubject = MysqlCrl.ourCa() ? MysqlAccountCert.caSubject() : null;
        if (caSubject == null) return "ca";
        String own = MysqlAccountRequire.bound(MysqlAccountCert.subject(user), caSubject);
        for (MysqlAccounts.Account a : hosts) {
            String now = MysqlAccountRequire.current(a.sslType(), a.subject(), a.issuer(), a.cipher());
            if (!MysqlAccountRequire.plain(now) && !own.equals(now)) return "outside";
        }
        return JSONObject.NULL;
    }

    /**
     * Binds an account made by hand: kept as bound with what each host required, a certificate for outside made for it,
     * then every host made to require its own subject and the panel's CA. On any failure what was done is undone (the
     * hosts written back, the certificate revoked, the row removed) and Refused or IOException says why. Root only.
     */
    public static MysqlAccountCert.Outside bind(Connection root, String user) throws Refused, IOException, SQLException {
        // MysqlAccounts' lock: the start's run (applyAll) never reads the bound list half way through a bind.
        synchronized (MysqlAccounts.class) {
            return bindLocked(root, user);
        }
    }

    private static MysqlAccountCert.Outside bindLocked(Connection root, String user) throws Refused, IOException, SQLException {
        if (!org.daemoxcp.web.security.SafeNames.mysqlUser(user)) throw new Refused("name");
        Map<String, String> ours = MysqlAccounts.panel.get();
        Map<String, String> bound = store.get();
        if (ours == null || bound == null) throw new IOException("the panel's list or the bound list could not be read");
        if (ours.containsKey(user)) throw new Refused("panel");
        if (bound.containsKey(user)) throw new Refused("already");
        List<MysqlAccounts.Account> hosts = hostsOf(root, user);
        if (hosts.isEmpty()) throw new Refused("none");
        Object why = whyNot(user, hosts);
        if (why instanceof String w) throw new Refused(w);
        String caSubject = MysqlAccountCert.caSubject();
        if (caSubject == null) throw new Refused("ca");
        String clause = MysqlAccountRequire.bound(MysqlAccountCert.subject(user), caSubject);
        JSONObject previous = new JSONObject();
        for (MysqlAccounts.Account a : hosts) previous.put(a.host(), MysqlAccountRequire.current(a.sslType(), a.subject(), a.issuer(), a.cipher()));
        if (!writer.bind(user, previous.toString())) throw new IOException("the bound account could not be kept");
        MysqlAccountCert.Outside made = null;
        List<MysqlAccounts.Account> written = new ArrayList<>();
        try {
            made = MysqlAccountCert.outside(user, true);
            // Kept before MySQL requires it: a certificate the list does not have could not be revoked.
            if (!writer.keep(user, made)) throw new IOException("the certificate's record could not be kept: it could not be revoked from the list");
            try (Statement st = root.createStatement()) {
                for (MysqlAccounts.Account a : hosts) {
                    st.execute("ALTER USER `" + user + "`@'" + a.host() + "' " + clause);
                    written.add(a);
                    afterHost.accept(a.host());
                }
            }
            LOGGER.info("[MysqlBoundAccounts] DONE: " + user + " bound to its own certificate on " + written.size() + " host(s)");
            return made;
        } catch (IOException | SQLException | RuntimeException e) {
            undo(root, user, clause, previous, written, made);
            throw e;
        }
    }

    /** A bind that failed half way: the hosts written back, its certificate revoked, its row removed. */
    private static void undo(Connection root, String user, String clause, JSONObject previous, List<MysqlAccounts.Account> written,
                             MysqlAccountCert.Outside made) {
        try (Statement st = root.createStatement()) {
            for (MysqlAccounts.Account a : written) {
                String back = previous.optString(a.host(), "");
                if (back.equals(clause)) continue;   // bound by hand to its own subject already: as it was
                st.execute("ALTER USER `" + user + "`@'" + a.host() + "' " + (MysqlAccountRequire.plain(back) ? back : MysqlAccountRequire.SSL));
            }
        } catch (SQLException e) {
            LOGGER.warning("[MysqlBoundAccounts] " + user + ": a host not written back after a failed bind: MySQL error " + e.getErrorCode());
        }
        if (made != null) {
            try {
                MysqlCrl.revoke(made.certPem());
                MysqlAccountCert.crlApply.run();
            } catch (IOException e) {
                LOGGER.warning("[MysqlBoundAccounts] " + user + ": the certificate of a failed bind NOT revoked: " + e.getMessage());
            }
        }
        if (!writer.unbind(user)) LOGGER.warning("[MysqlBoundAccounts] " + user + ": the row of a failed bind not removed");
    }

    /**
     * Unbinds an account: its certificates for outside revoked first, then each host given back what it had (an open one
     * what the switch says), then its row removed. A revocation refused stops it before anything else changes.
     */
    public static String unbind(Connection root, String user, boolean requireClient) throws Refused, IOException, SQLException {
        synchronized (MysqlAccounts.class) {
            return unbindLocked(root, user, requireClient);
        }
    }

    private static String unbindLocked(Connection root, String user, boolean requireClient) throws Refused, IOException, SQLException {
        if (!org.daemoxcp.web.security.SafeNames.mysqlUser(user)) throw new Refused("name");
        Map<String, String> bound = store.get();
        if (bound == null) throw new IOException("the bound list could not be read");
        if (!bound.containsKey(user)) throw new Refused("notBound");
        String revoked = MysqlAccountCert.revokeOutside(user::equals);
        if (revoked != null && revoked.startsWith("NOT")) throw new IOException(revoked);
        JSONObject previous;
        try {
            previous = new JSONObject(bound.get(user));
        } catch (RuntimeException e) {
            previous = new JSONObject();
        }
        int written = 0;
        try (Statement st = root.createStatement()) {
            for (MysqlAccounts.Account a : hostsOf(root, user)) {
                if (a.host() == null || !MysqlAccounts.HOST.matcher(a.host()).matches()) continue;
                st.execute("ALTER USER `" + user + "`@'" + a.host() + "' " + MysqlAccountRequire.back(a.host(), previous.optString(a.host(), ""), requireClient));
                written++;
            }
        }
        if (!writer.unbind(user)) throw new IOException("the bound account's row could not be removed");
        String done = user + " unbound: " + written + " host(s) given back what they had" + (revoked == null ? "" : "; " + revoked);
        LOGGER.info("[MysqlBoundAccounts] DONE: " + done);
        return done;
    }

    /** The hosts of a user in MySQL, as root. */
    static List<MysqlAccounts.Account> hostsOf(Connection root, String user) throws SQLException {
        List<MysqlAccounts.Account> out = new ArrayList<>();
        for (MysqlAccounts.Account a : MysqlAccounts.accounts(root)) if (user.equals(a.user())) out.add(a);
        return out;
    }

    /**
     * At every start, from {@link MysqlAccounts#applyAll}: a bound account no longer in MySQL, or one the panel's list now
     * has, loses its row; for one gone, its certificates for outside are revoked. Returns what was done, or null.
     */
    static String tidy(Set<String> inMysql, Map<String, String> ours, Map<String, String> bound) {
        if (bound == null) return null;
        List<String> done = new ArrayList<>();
        for (String u : bound.keySet()) {
            boolean gone = !inMysql.contains(u);
            if (!gone && !ours.containsKey(u)) continue;
            // Gone: its certificates revoked first, so a refusal leaves the row for the next start to try again.
            String revoked = gone ? MysqlAccountCert.revokeOutside(u::equals) : null;
            if (revoked != null && revoked.startsWith("NOT")) {
                LOGGER.warning("[MysqlBoundAccounts] " + u + " gone from MySQL: " + revoked + "; its row kept, tried again at the next start");
                continue;
            }
            if (!writer.unbind(u)) {
                LOGGER.warning("[MysqlBoundAccounts] " + u + ": its row not removed (" + (gone ? "gone from MySQL" : "now the panel's") + ")");
                continue;
            }
            done.add(u + (gone ? " gone from MySQL" : " now the panel's") + (revoked == null ? "" : " (" + revoked + ")"));
        }
        return done.isEmpty() ? null : "bound accounts tidied: " + String.join(", ", done);
    }
}
