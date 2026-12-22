package org.daemoxcp.web.system;

import org.json.JSONObject;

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
 * Where a site's MySQL user may connect from: this machine only ({@code 'localhost'}), or from outside too
 * ({@code '%'}), and then only from the addresses of the MySQL page's list, which pf alone lets in (MysqlClients)
 * (29/11/2026, security review, M6). The owner's decision: chosen when the user is made, this machine by default, and
 * changed later by a switch on the databases page; the users made before stay {@code '%'}.
 *
 * <p>Measured on the VM (MySQL 8.4.13, skip_name_resolve off): {@code 'localhost'} matches both the socket and TCP
 * from 127.0.0.1 (MySQL resolves 127.0.0.1 to localhost), {@code '%'} matches everything, {@code '127.0.0.1'} TCP only.
 * RENAME USER takes the password, the grants and the connection limit to the new host.
 *
 * <p>But it does not take the stored objects: MySQL 8.4 renames an account that is the DEFINER of a procedure, a
 * view or a trigger, and leaves them to a definer that no longer exists. Measured: after the rename the procedure,
 * the view and every INSERT on a table with a trigger failed with "ERROR 1449: The user specified as a definer
 * ('p4r'@'%') does not exist". So a user that is the definer of anything stays where it is, and the page says why;
 * a new user owns nothing yet, so the choice made at its creation always applies.
 *
 * <p>What an account requires is MysqlAccounts' (MYSQL-ACCOUNT-CERTS.md, 19/12/2026): at its new host it gets what the
 * rule says there, its own certificate, or TLS without one for an open account while the "require client certificate"
 * switch is off (RENAME USER alone keeps the requirement it had: measured on the VM).
 */
public final class SiteMysqlHost {

    private static final Logger LOGGER = Logger.getLogger(SiteMysqlHost.class.getName());

    private SiteMysqlHost() {}

    /** This machine only, and from outside too. */
    public static final String LOCAL = "localhost", OPEN = "%";

    /** The host for a new user: open if asked, this machine otherwise. */
    public static String forNew(boolean open) {
        return open ? OPEN : LOCAL;
    }

    /** The hosts of these users among the two the panel gives ('%' first when a user had both by hand). */
    public static Map<String, String> hosts(Connection root, List<String> users) throws SQLException {
        Map<String, String> out = new LinkedHashMap<>();
        try (PreparedStatement p = root.prepareStatement("SELECT User, Host FROM mysql.user WHERE Host IN ('%', 'localhost') ORDER BY Host = '%' DESC")) {
            try (ResultSet rs = p.executeQuery()) {
                while (rs.next()) {
                    String u = rs.getString(1);
                    if (users.contains(u)) out.putIfAbsent(u, rs.getString(2));
                }
            }
        }
        return out;
    }

    /** The host of one user, or null if it has neither. */
    public static String of(Connection root, String user) throws SQLException {
        return hosts(root, List.of(user)).get(user);
    }

    /** MySQL's own databases: never a site's, in any case of letters (security review 01/12/2026, F5, F9). */
    public static final java.util.Set<String> SYSTEM_DATABASES = java.util.Set.of("mysql", "information_schema", "performance_schema", "sys");

    /** Whether this is one of MySQL's own databases, whatever the case of its letters. Pure. */
    public static boolean systemDatabase(String db) {
        return db != null && SYSTEM_DATABASES.contains(db.toLowerCase(java.util.Locale.ROOT));
    }

    /**
     * A database's name as GRANT and REVOKE must have it to mean that database only (security review 01/12/2026, F5).
     * In a grant on a database, MySQL reads _ and % as wildcards ("The _ and % wildcards are permitted when specifying
     * database names in GRANT statements", MySQL 8.4 manual, GRANT): a user given ALL on {@code db_1} also had every
     * database {@code dbX1}, and one given {@code my_ql} had {@code mysql}. Each is escaped with a backslash. Pure.
     */
    public static String grantName(String db) {
        return db.replace("\\", "\\\\").replace("_", "\\_").replace("%", "\\%");
    }

    /** Whether an account of this name exists in MySQL, at any host (security review 01/12/2026, F42, F43). */
    public static boolean existsAnywhere(Connection root, String user) throws SQLException {
        try (PreparedStatement p = root.prepareStatement("SELECT 1 FROM mysql.user WHERE User = ? LIMIT 1")) {
            p.setString(1, user);
            try (ResultSet rs = p.executeQuery()) {
                return rs.next();
            }
        }
    }

    /**
     * The account the panel made for this pair of its list (user, database): of the two hosts the panel gives
     * ('localhost', '%'), the one with a grant on that database (security review 01/12/2026, F42, F43). Until then the
     * panel took '%' first: a name the panel had adopted beside an account made by hand at '%' (a replication user, say)
     * had its password changed on the hand-made one. If neither has the grant and the name has one of the two only, that
     * one (a grant taken away by hand). Null if the name has neither; IllegalStateException if both could be it.
     */
    public static String ofPair(Connection root, String user, String database) throws SQLException {
        List<String> candidates = new ArrayList<>(), granted = new ArrayList<>();
        try (PreparedStatement p = root.prepareStatement("SELECT Host FROM mysql.user WHERE User = ? AND Host IN ('%', 'localhost')")) {
            p.setString(1, user);
            try (ResultSet rs = p.executeQuery()) {
                while (rs.next()) candidates.add(rs.getString(1));
            }
        }
        for (String h : candidates) {
            try (PreparedStatement p = root.prepareStatement("SELECT 1 FROM mysql.db WHERE User = ? AND Host = ? AND (Db = ? OR Db = ?) LIMIT 1")) {
                p.setString(1, user);
                p.setString(2, h);
                p.setString(3, database);
                p.setString(4, grantName(database));
                try (ResultSet rs = p.executeQuery()) {
                    if (rs.next()) granted.add(h);
                }
            }
        }
        if (granted.size() == 1) return granted.get(0);
        if (granted.isEmpty() && candidates.size() == 1) return candidates.get(0);
        if (candidates.isEmpty()) return null;
        throw new IllegalStateException("the MySQL user " + user + " has an account both at 'localhost' and at '%', and which one is"
                + " the panel's for " + database + " cannot be told: change it by hand");
    }

    /** How many stored objects this account is the DEFINER of: routines, views, triggers, events. */
    static int ownedObjects(Connection root, String user, String host) throws SQLException {
        String definer = user + "@" + host;
        int n = 0;
        for (String q : List.of("SELECT COUNT(*) FROM information_schema.routines WHERE definer = ?",
                "SELECT COUNT(*) FROM information_schema.views WHERE definer = ?",
                "SELECT COUNT(*) FROM information_schema.triggers WHERE definer = ?",
                "SELECT COUNT(*) FROM information_schema.events WHERE definer = ?")) {
            try (PreparedStatement p = root.prepareStatement(q)) {
                p.setString(1, definer);
                try (ResultSet rs = p.executeQuery()) {
                    if (rs.next()) n += rs.getInt(1);
                }
            }
        }
        return n;
    }

    /**
     * The statements that move a user from one host to the other, with what it requires there (MysqlAccounts: its own
     * certificate, or TLS without one for an open account while the switch is off). The names must be checked before
     * (SafeNames): RENAME USER takes no parameters, and the clause comes from MysqlAccountRequire, checked there. Pure.
     */
    static List<String> moveStatements(String user, String from, String to, String require) {
        List<String> out = new ArrayList<>();
        out.add("RENAME USER `" + user + "`@'" + from + "' TO `" + user + "`@'" + to + "'");
        out.add("ALTER USER `" + user + "`@'" + to + "' " + require);
        return out;
    }

    /** What the account requires at its new host, asked only once it is moving (root makes its certificate then). */
    @FunctionalInterface
    public interface Require {
        String at(boolean open) throws java.io.IOException;
    }

    /**
     * The user moved to this machine only, or opened to the list: {"success": true, "host": ...}, or
     * {"success": false, "errorKey": ..., "n": ...}. A user that owns stored objects is not moved.
     */
    public static JSONObject set(Connection root, String user, boolean open, Require require) throws SQLException, java.io.IOException {
        if (!org.daemoxcp.web.security.SafeNames.mysqlUser(user)) return refusal("server.db.remote.badUser", 0);
        String from = of(root, user);
        if (from == null) return refusal("server.db.remote.noAccount", 0);
        String to = forNew(open);
        if (from.equals(to)) return new JSONObject().put("success", true).put("host", to).put("changed", false);
        int owned = ownedObjects(root, user, from);
        if (owned > 0) return refusal("server.db.remote.owns", owned);
        String clause = require.at(open);
        try (Statement st = root.createStatement()) {
            for (String s : moveStatements(user, from, to, clause)) st.execute(s);
        }
        LOGGER.info("[SiteMysqlHost] " + user + ": " + (open ? "open from outside (only the MySQL page's list gets in)" : "this machine only"));
        return new JSONObject().put("success", true).put("host", to).put("changed", true);
    }

    private static JSONObject refusal(String key, int n) {
        return new JSONObject().put("success", false).put("errorKey", key).put("n", n);
    }

    /**
     * MySQL's "require client certificate" switch (MysqlTlsActions), a setting of the root part's: in the work part asked
     * to it (WorkOps "mysql_require_client", ROOT-REDUCTION.md stage 2), never read from a database of its own.
     */
    public static boolean requireClient() throws java.io.IOException {
        if (org.daemoxcp.web.util.Shell.inWorkPart())
            return WorkOps.call("mysql_require_client", null).optBoolean("requireClient");
        return org.daemoxcp.web.Main.dbManager.getMysqlSslConfigDb().optInt("requireClient", 0) == 1;
    }
}
