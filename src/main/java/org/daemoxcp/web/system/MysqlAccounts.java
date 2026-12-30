package org.daemoxcp.web.system;

import org.json.JSONObject;

import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;

/**
 * MySQL's accounts as {@link MysqlAccountRequire} says, each with its own certificate (MysqlAccountCert,
 * MYSQL-ACCOUNT-CERTS.md, 19/12/2026): the one place that writes what an account requires.
 *
 * <p>Until then four places wrote it, each its own way: the creation (REQUIRE SSL, or X509 for an open account while the
 * switch was on), the host move, and the switch and every change of MySQL's server certificate, which rewrote every
 * account not of this machine to X509 or NONE. Now they all ask here: the creation and the move for the clause of the
 * account they write (in the work part, through WorkOps "mysql_account_require"), the switch, the server certificate and
 * every start for all of them ({@link #applyAll}). Root signs the certificates; only root runs this.
 *
 * <p>The panel's accounts are those of its list (mysql_users); a connector's own ({@code cdc_...@'127.0.0.1'},
 * DebeziumUser) is left as it is here. Nothing is done when the list cannot be read: an account of the panel would
 * otherwise be taken for one made by hand.
 */
public final class MysqlAccounts {

    private static final Logger LOGGER = Logger.getLogger(MysqlAccounts.class.getName());

    private MysqlAccounts() {}

    /** A host as it goes between quotes into ALTER USER: the characters of a host, nothing else. */
    static final java.util.regex.Pattern HOST = java.util.regex.Pattern.compile("[A-Za-z0-9.:%_-]{1,255}");

    /** The panel's accounts, user to site (null: none), from its list; null when the list could not be read. */
    static volatile java.util.function.Supplier<Map<String, String>> panel = MysqlAccounts::panelAccounts;

    static Map<String, String> panelAccounts() {
        if (org.daemoxcp.web.Main.dbManager == null) return null;
        List<JSONObject> rows = org.daemoxcp.web.Main.dbManager.mysqlUserRowsRead();
        if (rows == null) return null;
        Map<String, String> out = new LinkedHashMap<>();
        for (JSONObject r : rows) {
            String site = r.optString("site", "");
            out.putIfAbsent(r.optString("username", ""), site.isEmpty() ? null : site);
        }
        return out;
    }

    /**
     * The clause for one of the panel's accounts, its certificate made first when the rule wants one (root only).
     * IOException when the certificate could not be made: the account is then not written.
     */
    public static String requireFor(String user, boolean local, String site, boolean requireClient) throws IOException {
        if (!MysqlAccountRequire.wantsOwnCert(local, site, requireClient)) {
            // No certificate of its own wanted (open, no site, the switch off): one made before (a site had it, or the
            // switch was on) revoked and removed, never left valid where it was given.
            if (java.nio.file.Files.exists(MysqlAccountCert.of(user), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                String done = MysqlAccountCert.forget(user);
                if (done != null) LOGGER.info("[MysqlAccounts] DONE: " + done + " (no certificate of its own wanted now)");
            }
            return "REQUIRE SSL";
        }
        if (!MysqlCrl.ourCa()) return MysqlAccountRequire.clause(local, site, requireClient, null, null);
        String issuer = MysqlAccountCert.caSubject();
        if (issuer == null) throw new IOException("the CA's subject could not be read, or cannot be quoted");
        String done = MysqlAccountCert.ensure(user, site);
        if (done != null) LOGGER.info("[MysqlAccounts] DONE: " + done);
        if (site != null) {
            // The site's copy at once (an account being made is not in the panel's list yet): one the site could not
            // be given is said, and the account is made all the same (its site reaches it once the copy is there).
            try {
                SiteMysqlTls.add(site, user);
            } catch (IOException e) {
                LOGGER.warning("[MysqlAccounts] " + user + ": its certificate's copy not placed in " + site + ": " + e.getMessage());
            }
        }
        return MysqlAccountRequire.bound(MysqlAccountCert.subject(user), issuer);
    }

    /** A site the panel does not have (no nginx file of its: VirtualHost): no account is made or given to it. */
    public static final class UnknownSite extends IOException {
        public UnknownSite(String site) { super("not a site of the panel: " + site); }
    }

    /** The panel's sites (VirtualHost's inventory, null when unreadable); a test's own list. */
    static volatile java.util.function.Supplier<List<String>> sites = VirtualHost::inventoryRead;

    /** Root: none, or one of the panel's sites. */
    static boolean knownSite(String site) {
        if (site == null) return true;
        List<String> all = sites.get();
        return all != null && all.contains(site);
    }

    /**
     * The panel's list with a site the panel no longer has read as none (said in the log): its account then gets the
     * certificate of an account with no site, and the one the site had is revoked. With the sites unreadable the list as
     * it is. Pure but for the log.
     */
    static Map<String, String> withKnownSites(Map<String, String> ours, List<String> known) {
        if (ours == null || known == null) return ours;
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : ours.entrySet()) {
            String site = e.getValue();
            if (site != null && !known.contains(site)) {
                LOGGER.warning("[MysqlAccounts] " + e.getKey() + ": its site " + site + " is no longer one of the panel's: read as no site");
                site = null;
            }
            out.put(e.getKey(), site);
        }
        return out;
    }

    /**
     * The clause for an account about to be written (made, or moved to a host), from either part: in the work part asked
     * to root (WorkOps "mysql_account_require"). A site the panel does not have: UnknownSite, nothing made.
     */
    public static String require(String user, boolean open, String site) throws IOException {
        if (org.daemoxcp.web.util.Shell.inWorkPart()) {
            JSONObject a = WorkOps.call("mysql_account_require", new JSONObject().put("user", user).put("open", open).put("site", site == null ? "" : site));
            if (a.optBoolean("unknown_site")) throw new UnknownSite(site);
            return a.getString("require");
        }
        if (!knownSite(site)) throw new UnknownSite(site);
        return requireFor(user, !open, site, SiteMysqlHost.requireClient());
    }

    /**
     * An account given to a site, or to none (the databases page, MYSQL-ACCOUNT-CERTS.md stage 2), from either part: root
     * applies the rule as the list will say (its certificate made for that use, the one before revoked); the work part
     * writes the list only after. False when the account is not the panel's or a connector of before uses it; UnknownSite
     * for a site the panel does not have.
     */
    public static boolean setSite(String user, String site) throws IOException {
        if (org.daemoxcp.web.util.Shell.inWorkPart()) {
            JSONObject a = WorkOps.call("mysql_account_site", new JSONObject().put("user", user).put("site", site == null ? "" : site));
            if (a.optBoolean("unknown_site")) throw new UnknownSite(site);
            return a.optBoolean("done");
        }
        try (Connection c = org.daemoxcp.web.db.MysqlLocal.root(org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword(), "mysql")) {
            return moveToSite(c, user, site, SiteMysqlHost.requireClient());
        } catch (SQLException e) {
            throw new IOException("MySQL error " + e.getErrorCode());
        }
    }

    /** Root: {@link #setSite} on a connection of its. */
    static boolean moveToSite(Connection root, String user, String site, boolean requireClient) throws SQLException, UnknownSite {
        if (!knownSite(site)) throw new UnknownSite(site);
        Map<String, String> ours = withKnownSites(panel.get(), sites.get());
        if (ours == null || !ours.containsKey(user)) return false;
        Map<String, String> then = new LinkedHashMap<>(ours);
        then.put(user, site);
        return applyOne(root, user, requireClient, then);
    }

    /**
     * Root, a site deleted (SiteOps): the accounts it used get no site in the panel's list (the work part's), then the rule
     * on every account: theirs made again as accounts with no site, the ones the site had revoked. How many accounts it
     * used; -1 when the list could not be changed (the next start reads the site as gone anyway). Never throws.
     */
    public static int siteGone(String site) {
        if (!org.daemoxcp.web.security.SafeNames.site(site)) return -1;
        int cleared;
        try {
            if (org.daemoxcp.web.Main.dbManager.mysqlUsersLocal()) cleared = org.daemoxcp.web.Main.dbManager.clearMysqlUsersSite(site);
            else cleared = WorkPart.call("mysql_users_site_gone", new JSONObject().put("site", site), 15).optInt("cleared", -1);
        } catch (IOException | RuntimeException e) {
            LOGGER.warning("[MysqlAccounts] the accounts of the deleted site " + site + " not changed in the panel's list: " + e.getMessage());
            cleared = -1;
        }
        if (cleared == 0) return 0;
        String password = org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword();
        try {
            if (password != null && !password.isEmpty()) applyAll(password, SiteMysqlHost.requireClient());
        } catch (IOException e) {
            org.daemoxcp.web.db.MysqlLocal.notDone(LOGGER, "[MysqlAccounts] the accounts of the deleted site " + site + ": the rule not applied now, it is at the next start", e);
        }
        if (cleared > 0) LOGGER.info("[MysqlAccounts] DONE: the deleted site " + site + " used " + cleared + " account" + (cleared == 1 ? "" : "s")
                + ": now with no site, their certificates made again");
        return cleared;
    }

    /**
     * An account the panel no longer has (its database deleted): its certificate revoked and removed, and its certificates
     * for outside revoked, from either part.
     */
    public static void forget(String user) {
        try {
            if (org.daemoxcp.web.util.Shell.inWorkPart()) WorkOps.call("mysql_account_forget", new JSONObject().put("user", user));
            else forgetHere(user);
        } catch (Exception e) {
            LOGGER.warning("[MysqlAccounts] " + user + ": its certificate not removed now (" + e.getMessage() + "): it goes at the next start");
        }
    }

    /** Root's side of {@link #forget}. */
    static void forgetHere(String user) throws IOException {
        String done = MysqlAccountCert.forget(user);
        if (done != null) LOGGER.info("[MysqlAccounts] DONE: " + done);
        outsideGone(user::equals);
        copies(withKnownSites(panel.get(), sites.get()));
    }

    /** The SSL page's certificates for outside of the accounts gone revoked (MysqlAccountCert.revokeOutside), said. */
    static void outsideGone(java.util.function.Predicate<String> gone) {
        String done = MysqlAccountCert.revokeOutside(gone);
        if (done == null) return;
        if (done.startsWith("NOT")) LOGGER.warning("[MysqlAccounts] " + done);
        else LOGGER.info("[MysqlAccounts] DONE: " + done);
    }

    /** The sites' copies as the list says (SiteMysqlTls), what changed said. */
    static void copies(Map<String, String> ours) {
        List<String> changed = SiteMysqlTls.sync(ours, sites.get());
        if (!changed.isEmpty()) LOGGER.info("[MysqlAccounts] DONE: the sites' copies of the certificates: " + String.join("; ", changed));
    }

    /** One account of mysql.user, as read. */
    record Account(String user, String host, String sslType, String subject, String issuer, String cipher) {}

    /** MySQL's accounts but root, the anonymous one and MySQL's own. */
    static List<Account> accounts(Connection root) throws SQLException {
        List<Account> out = new ArrayList<>();
        try (PreparedStatement p = root.prepareStatement("SELECT User, Host, ssl_type, CONVERT(x509_subject USING utf8mb4),"
                + " CONVERT(x509_issuer USING utf8mb4), CONVERT(ssl_cipher USING utf8mb4) FROM mysql.user"
                + " WHERE User NOT IN ('root', '') AND User NOT LIKE 'mysql.%' ORDER BY User, Host");
             ResultSet rs = p.executeQuery()) {
            while (rs.next()) out.add(new Account(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6)));
        }
        return out;
    }

    /** What was done by {@link #applyAll}: accounts written, left as they were, certificates forgotten. */
    record Done(int written, int left, int forgotten) {}

    /**
     * Every account of MySQL as the rule says, and the certificates of accounts the panel no longer has forgotten, their
     * certificates for outside revoked (MysqlAccountCert.revokeOutside). Null
     * when MySQL or the panel's list could not be read (nothing done then).
     */
    public static synchronized Done applyAll(Connection root, boolean requireClient) throws SQLException {
        Map<String, String> ours = withKnownSites(panel.get(), sites.get());
        if (ours == null) {
            LOGGER.warning("[MysqlAccounts] the panel's list of MySQL users could not be read: no account's requirement changed");
            return null;
        }
        // The accounts made by hand and bound to their own certificate (MysqlBoundAccounts): written as bound. When their
        // list cannot be read the accounts made by hand are left as they are, never taken for unbound.
        Map<String, String> bound = MysqlBoundAccounts.store.get();
        if (bound == null) LOGGER.warning("[MysqlAccounts] the bound accounts' list could not be read: the accounts made by hand left as they are");
        int written = 0, left = 0, forgotten = 0;
        java.util.Set<String> inMysql = new java.util.HashSet<>();
        try (Statement st = root.createStatement()) {
            for (Account a : accounts(root)) {
                inMysql.add(a.user());
                int r = applyTo(st, a, ours, bound == null ? null : bound.keySet(), requireClient);
                if (r > 0) written++;
                else if (r < 0) left++;
            }
        }
        String tidied = MysqlBoundAccounts.tidy(inMysql, ours, bound);
        if (tidied != null) LOGGER.info("[MysqlAccounts] DONE: " + tidied);
        for (String u : MysqlAccountCert.stored()) {
            if (ours.containsKey(u)) continue;
            try {
                String done = MysqlAccountCert.forget(u);
                if (done != null) {
                    LOGGER.info("[MysqlAccounts] DONE: " + done + " (not in the panel's list)");
                    forgotten++;
                }
            } catch (IOException e) {
                LOGGER.warning("[MysqlAccounts] " + u + ": its certificate not removed: " + e.getMessage());
            }
        }
        // The certificates for outside of an account no longer the panel's nor bound: revoked (a bound one's are its own).
        outsideGone(u -> !ours.containsKey(u) && bound != null && !bound.containsKey(u));
        copies(ours);
        return new Done(written, left, forgotten);
    }

    /**
     * One account as the rule says: 1 when written, 0 when it already was (or is not the panel's to write), -1 when left as
     * it was (said in the log).
     */
    static int applyTo(Statement st, Account a, Map<String, String> ours, java.util.Set<String> bound, boolean requireClient) {
        // A connector's own: it requires Debezium's certificate, written by DebeziumUser when it is made and by
        // ConnectorOwnUsers.bind at the start, once its connector gives that certificate (never before: it would stop it).
        if ("127.0.0.1".equals(a.host()) && DebeziumUser.isOwn(a.user())) return 0;
        if (!org.daemoxcp.web.security.SafeNames.mysqlUser(a.user()) || a.host() == null || !HOST.matcher(a.host()).matches()) {
            LOGGER.info("[MysqlAccounts] a MySQL account left as it is: its name or host is not one the panel gives");
            return -1;
        }
        boolean local = MysqlAccountRequire.localHost(a.host());
        String want;
        if (ours.containsKey(a.user()) && connectorsUse.contains(a.user())) {
            LOGGER.info("[MysqlAccounts] " + a.user() + "@" + a.host() + " left as it is: " + (usersKnown ? "a connector of before logs in with it"
                    + " (with Debezium's certificate): delete that connector and make it again on the Kafka page"
                    : "it has the rights of a connector, and Kafka Connect did not say whether one logs in with it"));
            return -1;
        }
        if (ours.containsKey(a.user())) {
            try {
                want = requireFor(a.user(), local, ours.get(a.user()), requireClient);
            } catch (IOException | RuntimeException e) {
                LOGGER.warning("[MysqlAccounts] " + a.user() + "@" + a.host() + " left as it is: its certificate not made (" + e.getMessage() + ")");
                return -1;
            }
        } else if (bound != null && bound.contains(a.user())) {
            // Made by hand and bound on the owner's request: its own subject and the panel's CA on every host, whatever
            // the switch; without the panel's CA left as it is (nothing could be signed for it).
            String caSubject = MysqlAccountCert.caSubject();
            if (caSubject == null) {
                LOGGER.info("[MysqlAccounts] " + a.user() + "@" + a.host() + " left as it is: bound, but the CA is not the panel's");
                return -1;
            }
            want = MysqlAccountRequire.bound(MysqlAccountCert.subject(a.user()), caSubject);
        } else {
            // Made by hand: by the switch; with the bound list not read, left as it is (it may be a bound one). A requirement
            // set by hand that is none of the switch's (a subject, an issuer, a cipher of someone's choice) is left too: the
            // panel never writes over what it could not write back, nor lowers it (MYSQL-ACCOUNT-CERTS.md 3.1).
            if (bound == null) return 0;
            want = MysqlAccountRequire.clauseForOther(local, requireClient);
            if (want == null) return 0;
            if (!MysqlAccountRequire.plain(MysqlAccountRequire.current(a.sslType(), a.subject(), a.issuer(), a.cipher()))) return 0;
        }
        String now = MysqlAccountRequire.current(a.sslType(), a.subject(), a.issuer(), a.cipher());
        if (want.equals(now)) return 0;
        try {
            st.execute("ALTER USER `" + a.user() + "`@'" + a.host() + "' " + want);
            LOGGER.info("[MysqlAccounts] DONE: " + a.user() + "@" + a.host() + ": " + now + " -> " + want);
            return 1;
        } catch (SQLException e) {
            // By its code: MySQL's words only in the log of the server.
            LOGGER.warning("[MysqlAccounts] " + a.user() + "@" + a.host() + " left as it is (" + want + " refused: MySQL error " + e.getErrorCode() + ")");
            return -1;
        }
    }

    /**
     * One of the panel's accounts as the rule says, its certificate made first (root only): true when it is ready, false
     * when it is not the panel's, is not in MySQL, or was left as it was.
     */
    static boolean applyOne(Connection root, String user, boolean requireClient) throws SQLException {
        return applyOne(root, user, requireClient, withKnownSites(panel.get(), sites.get()));
    }

    /** The same, with the panel's list given. */
    static synchronized boolean applyOne(Connection root, String user, boolean requireClient, Map<String, String> ours) throws SQLException {
        if (ours == null || !ours.containsKey(user)) return false;
        boolean any = false;
        try (Statement st = root.createStatement()) {
            for (Account a : accounts(root)) {
                if (!a.user().equals(user)) continue;
                if (applyTo(st, a, ours, java.util.Set.of(), requireClient) < 0) return false;
                any = true;
            }
        }
        if (any) copies(ours);
        return any;
    }

    /**
     * Whether one of the panel's accounts is ready, with its own certificate where the rule wants one, from either part
     * (the SQL import asks before it connects): in the work part asked to root (WorkOps "mysql_account_ready").
     */
    public static boolean ready(String user) throws IOException {
        if (org.daemoxcp.web.util.Shell.inWorkPart())
            return WorkOps.call("mysql_account_ready", new JSONObject().put("user", user)).optBoolean("ready");
        try (Connection c = org.daemoxcp.web.db.MysqlLocal.root(org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword(), "mysql")) {
            return applyOne(c, user, SiteMysqlHost.requireClient());
        } catch (SQLException e) {
            throw new IOException("MySQL error " + e.getErrorCode());
        }
    }

    /** {@link #applyAll} with its own connection as root over MySQL's checked socket: how many left, -1 when not run. */
    public static int applyAll(String rootPassword, boolean requireClient) {
        try (Connection c = org.daemoxcp.web.db.MysqlLocal.root(rootPassword, "mysql")) {
            Done d = applyAll(c, requireClient);
            return d == null ? -1 : d.left();
        } catch (Exception e) {
            org.daemoxcp.web.db.MysqlLocal.notDone(LOGGER, "[MysqlAccounts] MySQL's accounts not checked", e);
            return -1;
        }
    }

    /**
     * The panel's accounts a connector still logs in with (a connector of before whose move to a user of its own did not
     * happen, ConnectorOwnUsers), as the start read them: left as they are, its certificate is Debezium's. A connector made
     * since logs in with its own user, so the set only shrinks until the next start.
     */
    static volatile java.util.Set<String> connectorsUse = java.util.Set.of();
    /** Whether {@link #connectorsUse} is filled in, so that the accounts can be gone through (MysqlAccountRenewal). */
    static volatile boolean lookedAtStart = false;
    /** Whether Kafka Connect said them; otherwise they are all the ones that may be, and it is asked again every day. */
    static volatile boolean usersKnown = false;

    /**
     * At every start, in SiteUserGrants' thread once the work part and the start's Kafka work have answered, with the
     * users the connectors log in with (null: not known, and then the ones that may be are left as they are). Silent when
     * nothing changed.
     */
    static void atBoot(java.util.Set<String> used) {
        try {
            boolean known = used != null;
            if (!known) {
                if (org.daemoxcp.web.Main.dbManager == null || !org.daemoxcp.web.Main.dbManager.isServiceInstalled("mysql")) return;
                used = SiteUserGrants.mayBeConnectors();
                if (used == null) {
                    LOGGER.info("[MysqlAccounts] the users the connectors log in with are not known: MySQL's accounts are left as they are for now");
                    return;
                }
            }
            connectorsUse = java.util.Set.copyOf(used);
            usersKnown = known;
            lookedAtStart = true;
            // The first start after the move from FreeBSD Web Panel: its accounts given their sites before they are
            // written, so that each site's copy is placed with its certificate.
            SitesBeforeUpdate.giveSites();
            if (!org.daemoxcp.web.util.Shell.run(java.time.Duration.ofSeconds(15), "service", "mysql-server", "status").success()) return;
            boolean requireClient = org.daemoxcp.web.Main.dbManager.getMysqlSslConfigDb().optInt("requireClient", 0) == 1;
            applyAll(org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword(), requireClient);
        } catch (Throwable e) {
            org.daemoxcp.web.db.MysqlLocal.notDone(LOGGER, "[MysqlAccounts] not checked at this start", e);
        }
    }
}
