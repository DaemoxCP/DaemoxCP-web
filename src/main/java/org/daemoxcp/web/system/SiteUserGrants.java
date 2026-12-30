package org.daemoxcp.web.system;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;

/**
 * The MySQL users of the sites without the rights of change data capture (26/11/2026).
 *
 * <p>Until today every user the panel created for a site also got {@code REPLICATION SLAVE, REPLICATION CLIENT} and
 * {@code RELOAD} on {@code *.*}, "for Debezium", whether Kafka was installed or not. With them a site whose PHP is taken
 * over, using the user and password of its own configuration file, can read the whole binlog (the rows of every other
 * site's database), freeze MySQL for everyone with {@code FLUSH TABLES WITH READ LOCK}, or reset the binlog. The users
 * of the sites now get only their own database; a connector gets a MySQL user of its own ({@link DebeziumUser}).
 *
 * <p>At startup, in the background: the users of the sites that still have those rights lose them. Not the ones an
 * existing connector logs in with: taking them away would stop that connector. Since 19/12/2026 such a connector, on
 * this machine's MySQL, first gets a user of its own at the same start (ConnectorOwnUsers, in KafkaAuth's start work,
 * which this waits for); one that keeps the site's user is said in the log, and the user goes when the connector is
 * created again with a user of its own. The users of the connectors ({@code cdc_...}) that no
 * connector uses any more go too. When Kafka is installed and Connect does not answer within a few minutes, nothing is
 * changed at this start: the users a connector uses are not known.
 */
public final class SiteUserGrants {

    private static final Logger LOGGER = Logger.getLogger(SiteUserGrants.class.getName());

    /**
     * The connections a site's user may hold at once (28/11/2026, security review, group C): MySQL's default is no limit
     * ("The default value for each limit is zero (no limit)", MySQL 8.4 manual, user-resources), so one site could take
     * all of max_connections (500) and every other site would stop. Its pool has at most 10 PHP processes; 30 leaves
     * room for its cron jobs and a client of its own.
     */
    public static final int MAX_USER_CONNECTIONS = 30;

    /** The global rights of change data capture that a site's user must not have. */
    static final List<String> CDC = List.of("REPLICATION SLAVE", "REPLICATION CLIENT", "RELOAD");

    private SiteUserGrants() {}

    /** The rights among {@link #CDC} that the lines of SHOW GRANTS give on *.*. Pure. */
    static Set<String> cdcRights(List<String> grants) {
        Set<String> out = new LinkedHashSet<>();
        for (String g : grants) {
            String u = g.toUpperCase(Locale.ROOT);
            int on = u.indexOf(" ON *.* TO ");
            if (!u.startsWith("GRANT ") || on < 0) continue;
            String rights = u.substring(6, on);
            if (rights.contains("ALL PRIVILEGES")) { out.addAll(CDC); continue; }
            for (String r : rights.split(",")) {
                String t = r.trim();
                if (CDC.contains(t)) out.add(t);
            }
        }
        return out;
    }

    /**
     * What to take away: the users with some of those rights, except the ones a connector uses. Pure.
     *
     * @param held  user -> the rights among {@link #CDC} it has
     * @param used  the users the existing connectors log in with
     */
    static Map<String, Set<String>> toRevoke(Map<String, Set<String>> held, Set<String> used) {
        Map<String, Set<String>> out = new LinkedHashMap<>();
        for (Map.Entry<String, Set<String>> e : held.entrySet())
            if (!e.getValue().isEmpty() && !used.contains(e.getKey())) out.put(e.getKey(), e.getValue());
        return out;
    }

    /**
     * At startup, in a thread of its own: Connect can take minutes to answer after a reboot.
     *
     * <p>As the service ({@code awaitWorkPart}) it first waits for the work part's first start: the panel's MySQL users
     * live in the work part's database (ROOT-REDUCTION.md stage 2), and this thread starts before the work part does.
     * Read at once, the list came back empty and every check here was skipped without a word: measured on the VM on
     * 05/12/2026, a grant on a pattern (F5) stayed one across restarts; the rest ran only because the wait for Kafka
     * Connect gave the work part the time to start, and without Kafka it was skipped too.
     */
    public static void startAtBoot(boolean awaitWorkPart) {
        StartWork.start("site-user-grants", () -> {
            try {
                grantsAndAccounts(awaitWorkPart);
            } finally {
                // Last, whatever happened above: the client certificates of before revoked and removed once every account
                // has its own and each site its copy (MYSQL-ACCOUNT-CERTS.md 3.5, 3.7, 20/12/2026), never earlier, so that
                // a site that read one keeps MySQL; and never left for another start, so that none stays valid.
                MysqlSharedCerts.afterAccountsAtBoot();
            }
        });
    }

    /** The thread's work before the certificates of before: the grants, then MySQL's accounts. */
    private static void grantsAndAccounts(boolean awaitWorkPart) {
        try {
            if (org.daemoxcp.web.Main.dbManager == null || !org.daemoxcp.web.Main.dbManager.isServiceInstalled("mysql")) return;
            if (!usersReadable(awaitWorkPart, java.time.Duration.ofSeconds(WorkPart.ANSWER_SECONDS + 30))) {
                // The terminal menu starts no work part: nothing to say there, the service checks at its start.
                if (awaitWorkPart)
                    LOGGER.warning("[SiteUserGrants] the work part did not answer: the sites' MySQL users are checked at the next start");
                return;
            }
        } catch (Throwable e) {
            org.daemoxcp.web.db.MysqlLocal.notDone(LOGGER, "[SiteUserGrants] not checked at this start", e);
            return;
        }
        try {
            escapeWildcardGrants();
        } catch (Throwable e) {
            org.daemoxcp.web.db.MysqlLocal.notDone(LOGGER, "[SiteUserGrants] the grants' database names not checked at this start", e);
        }
        Set<String> used = null;
        try {
            used = run(20);
        } catch (Throwable e) {
            org.daemoxcp.web.db.MysqlLocal.notDone(LOGGER, "[SiteUserGrants] not checked at this start", e);
        }
        // Then what every account requires (MYSQL-ACCOUNT-CERTS.md, 19/12/2026), with the users the connectors log in
        // with known: a site's account a connector of before still uses keeps what it has.
        MysqlAccounts.atBoot(used);
    }

    /**
     * True when the panel's MySQL users can be read: from the work part once its first start has answered (waited for
     * when {@code awaitWorkPart}), or here when this database still has them (before their move, or the work part's own).
     */
    static boolean usersReadable(boolean awaitWorkPart, java.time.Duration most) {
        if (awaitWorkPart) WorkPart.awaitFirstStart(most);
        return WorkPart.active() || org.daemoxcp.web.Main.dbManager.mysqlUsersLocal();
    }

    /**
     * Asked again by the daily renewal of the accounts' certificates, when the start could not know the connectors' users
     * (Kafka off, or MySQL installed after the panel started): until 29/12/2026 nothing asked again, and a panel left running
     * would have let every site's certificate end.
     */
    static void again() {
        Set<String> used = null;
        try {
            if (usersReadable(true, java.time.Duration.ofSeconds(30))) used = run(1);
        } catch (Throwable e) {
            org.daemoxcp.web.db.MysqlLocal.notDone(LOGGER, "[SiteUserGrants] not checked", e);
        }
        MysqlAccounts.atBoot(used);
    }

    /**
     * The sites' users a connector may be logging in with, when Kafka Connect does not say it: a connector cannot do without
     * the right to follow the changes, so only who has it. Null when MySQL or the list could not be read.
     */
    static Set<String> mayBeConnectors() {
        try {
            List<String> users = new ArrayList<>();
            for (org.json.JSONObject r : org.daemoxcp.web.Main.dbManager.mysqlUserRows()) users.add(r.optString("username", ""));
            users.removeIf(u -> !u.matches("[A-Za-z0-9_.-]{1,32}"));
            Set<String> out = new LinkedHashSet<>();
            try (Connection c = org.daemoxcp.web.db.MysqlLocal.root(org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword(), "")) {
                held(c, users, SiteMysqlHost.hosts(c, users)).forEach((u, rights) -> { if (!rights.isEmpty()) out.add(u); });
            }
            return out;
        } catch (Exception e) {
            org.daemoxcp.web.db.MysqlLocal.notDone(LOGGER, "[SiteUserGrants] who has a connector's rights is not known", e);
            return null;
        }
    }

    /** The rights of change data capture each of these users has; without those who have no account in MySQL. */
    private static Map<String, Set<String>> held(Connection c, List<String> users, Map<String, String> hosts) throws java.sql.SQLException {
        Map<String, Set<String>> held = new LinkedHashMap<>();
        try (Statement st = c.createStatement()) {
            for (String u : users) {
                List<String> grants = new ArrayList<>();
                String h = hosts.get(u);
                if (h == null) continue;
                try (ResultSet rs = st.executeQuery("SHOW GRANTS FOR `" + u.replace("`", "``") + "`@'" + h + "'")) {
                    while (rs.next()) grants.add(rs.getString(1));
                } catch (java.sql.SQLException noSuchAccount) {
                    continue;
                }
                held.put(u, cdcRights(grants));
            }
        }
        return held;
    }

    /** @param tries how many times Kafka Connect is asked, half a minute apart */
    static Set<String> run(int tries) throws Exception {
        if (org.daemoxcp.web.Main.dbManager == null || !org.daemoxcp.web.Main.dbManager.isServiceInstalled("mysql")) return null;
        String rootPassword = org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword();
        if (rootPassword.isEmpty()) return null;
        // The users the connectors log in with (database.user), when Kafka is installed.
        Set<String> used = new LinkedHashSet<>();
        if (org.daemoxcp.web.Main.dbManager.isServiceInstalled("kafka")) {
            // After the start's Kafka work (19/12/2026): a connector of before that logged in with a site's user has its
            // own by then (ConnectorOwnUsers), and that site's user loses the rights here, at this start.
            if (!KafkaAuth.awaitStart(java.time.Duration.ofMinutes(30))) {
                LOGGER.warning("[SiteUserGrants] Kafka's start work did not end in 30 minutes: the rights of the sites' users are checked at the next start");
                return null;
            }
            List<String> names = null;
            for (int i = 0; i < tries && names == null; i++) {
                if (i > 0) Thread.sleep(30_000);
                names = KafkaConnect.connectors();
                // Turned off by the administrator: it will not answer, and it is no fault (until 29/12/2026: ten minutes, then a warning).
                if (names == null && !KafkaConnectAtBoot.enabled.getAsBoolean() && !KafkaConnectAtBoot.running.getAsBoolean()) {
                    LOGGER.info("[SiteUserGrants] Kafka Connect is off: the rights of the sites' users are checked once it is on");
                    return null;
                }
            }
            if (names == null) {
                LOGGER.warning("[SiteUserGrants] Kafka Connect did not answer: the rights of the sites' users are checked at the next start");
                return null;
            }
            for (String n : names) {
                String u = KafkaConnect.config(n).optString("database.user", "");
                if (!u.isEmpty()) used.add(u);
            }
        }
        // The connectors' own users that no connector uses any more (a failed creation, Kafka reset or removed).
        DebeziumUser.dropUnused(used);

        List<String> users = siteUsers();
        if (users.isEmpty()) return used;

        try (Connection c = org.daemoxcp.web.db.MysqlLocal.root(rootPassword, "");
             Statement st = c.createStatement()) {
            // Each user's own host, 'localhost' or '%' (SiteMysqlHost, 29/11/2026): until then '%' was assumed.
            Map<String, String> hosts = SiteMysqlHost.hosts(c, users);
            Map<String, Set<String>> held = held(c, users, hosts);
            for (String u : used)
                if (held.getOrDefault(u, Set.of()).size() > 0)
                    LOGGER.info("[SiteUserGrants] the site user " + u + " keeps the rights of change data capture: a connector logs in"
                            + " with it. Create that connector again: it gets a MySQL user of its own, and this user loses them");
            Map<String, Set<String>> revoke = toRevoke(held, used);
            int done = 0;
            for (Map.Entry<String, Set<String>> e : revoke.entrySet()) {
                try {
                    st.execute("REVOKE " + String.join(", ", e.getValue()) + " ON *.* FROM `" + e.getKey().replace("`", "``") + "`@'" + hosts.get(e.getKey()) + "'");
                    done++;
                } catch (java.sql.SQLException ex) {
                    LOGGER.warning("[SiteUserGrants] " + e.getKey() + ": not revoked (" + ex.getErrorCode() + ")");
                }
            }
            if (done > 0)
                LOGGER.info("[SiteUserGrants] DONE: " + done + " site users no longer have REPLICATION or RELOAD on every database: "
                        + String.join(", ", revoke.keySet()));
            // The connections each site's user may hold at once, for the users made before the limit (28/11/2026).
            List<String> limited = new ArrayList<>();
            for (String u : held.keySet()) {
                try (java.sql.PreparedStatement q = c.prepareStatement("SELECT max_user_connections FROM mysql.user WHERE User = ? AND Host = ?")) {
                    q.setString(1, u);
                    q.setString(2, hosts.get(u));
                    try (ResultSet rs = q.executeQuery()) {
                        if (!rs.next() || rs.getInt(1) != 0) continue;
                    }
                    st.execute("ALTER USER `" + u.replace("`", "``") + "`@'" + hosts.get(u) + "' WITH MAX_USER_CONNECTIONS " + MAX_USER_CONNECTIONS);
                    limited.add(u);
                } catch (java.sql.SQLException ex) {
                    LOGGER.warning("[SiteUserGrants] " + u + ": no connection limit set (" + ex.getErrorCode() + ")");
                }
            }
            if (!limited.isEmpty())
                LOGGER.info("[SiteUserGrants] DONE: " + limited.size() + " site users hold at most " + MAX_USER_CONNECTIONS
                        + " connections at once: " + String.join(", ", limited));
        }
        return used;
    }

    /**
     * The grants the panel gave before 05/12/2026 on a database with _ or % in its name (security review 01/12/2026,
     * F5): MySQL reads them as wildcards, so the user of {@code db_1} also had every database {@code dbX1}, and one of
     * {@code my_ql} had {@code mysql}. Each becomes the same grant on that database only ({@link SiteMysqlHost#grantName}),
     * the old one revoked. Done once: an escaped grant is not found again.
     */
    static void escapeWildcardGrants() throws Exception {
        if (org.daemoxcp.web.Main.dbManager == null || !org.daemoxcp.web.Main.dbManager.isServiceInstalled("mysql")) return;
        String rootPassword = org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword();
        if (rootPassword.isEmpty()) return;
        List<org.json.JSONObject> rows = org.daemoxcp.web.Main.dbManager.mysqlUserRows();
        if (rows.isEmpty()) return;
        try (Connection c = org.daemoxcp.web.db.MysqlLocal.root(rootPassword, "")) {
            List<String> done = escapeWildcardGrants(c, rows);
            if (!done.isEmpty())
                LOGGER.info("[SiteUserGrants] DONE: " + done.size() + " grants now name their database only, not a pattern: " + String.join(", ", done));
        }
    }

    /** The same, on this connection as root, for these rows of the panel's list: the pairs changed. */
    static List<String> escapeWildcardGrants(Connection c, List<org.json.JSONObject> rows) throws java.sql.SQLException {
        List<String> done = new ArrayList<>();
        for (org.json.JSONObject r : rows) {
            String u = r.optString("username", ""), db = r.optString("database_name", "");
            if (!u.matches("[A-Za-z0-9_]{1,32}") || !db.matches("[A-Za-z0-9_]{1,64}")) continue;
            String escaped = SiteMysqlHost.grantName(db);
            if (escaped.equals(db)) continue;
            String h;
            try {
                h = SiteMysqlHost.ofPair(c, u, db);
            } catch (IllegalStateException twoAccounts) {
                LOGGER.info("[SiteUserGrants] " + u + ": an account both at 'localhost' and at '%', its grant on " + db + " left as it is");
                continue;
            }
            if (h == null) continue;
            try (java.sql.PreparedStatement q = c.prepareStatement("SELECT 1 FROM mysql.db WHERE User = ? AND Host = ? AND Db = ?")) {
                q.setString(1, u);
                q.setString(2, h);
                q.setString(3, db);
                try (ResultSet rs = q.executeQuery()) {
                    if (!rs.next()) continue;
                }
            }
            String account = "`" + u + "`@'" + h + "'";
            try (Statement st = c.createStatement()) {
                st.execute("GRANT ALL PRIVILEGES ON `" + escaped + "`.* TO " + account);
                st.execute("REVOKE ALL PRIVILEGES ON `" + db + "`.* FROM " + account);
                done.add(u + "@" + h + " on " + db);
            } catch (java.sql.SQLException ex) {
                LOGGER.warning("[SiteUserGrants] " + u + ": the grant on " + db + " not changed (" + ex.getErrorCode() + ")");
            }
        }
        return done;
    }

    /** The MySQL users the panel created for the sites (its table mysql_users). */
    static List<String> siteUsers() {
        List<String> out = new ArrayList<>();
        // Here or from the work part (ROOT-REDUCTION.md stage 2): the rows as stored, each name checked again.
        try {
            for (org.json.JSONObject r : org.daemoxcp.web.Main.dbManager.mysqlUserRows()) {
                String u = r.optString("username", "");
                if (u.matches("[A-Za-z0-9_.-]{1,32}") && !out.contains(u)) out.add(u);
            }
        } catch (Exception e) {
            return out;
        }
        return out;
    }
}
