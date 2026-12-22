package org.daemoxcp.web.system;

import org.json.JSONObject;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.i18n.I18n;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * Emptying a panel database ("Empty database" page): away go events, triggers, views,
 * procedures, functions and tables. The database and its user stay.
 *
 * Before, the mysql client was launched once per object, with the root password on the command
 * line (with ps anyone who has access to the server sees it) and the database name
 * pasted into the queries between quotes, protected only by doubling the quote. The client's
 * error lines ended up among the names to delete, and the response said "emptied" even when
 * some DROP had failed. Now:
 *  - one JDBC connection as root, as in DeleteDatabase: the password does not leave the panel's
 *    process. A single one for the whole emptying, because FOREIGN_KEY_CHECKS applies to the
 *    connection;
 *  - the lists come from information_schema with PreparedStatement, the database as a parameter;
 *  - the database name passes only if it is shaped like the ones the panel creates, is
 *    in the panel's list and is not one of MySQL's own databases;
 *  - DROPs do not accept parameters: every name goes between backticks, with the inner ones
 *    doubled, and is qualified with the database;
 *  - what was really deleted is counted and at the end it is checked again: if something has
 *    not gone away, the response says so.
 */
public final class EmptyDatabase {

    private static final Logger LOGGER = Logger.getLogger(EmptyDatabase.class.getName());

    private EmptyDatabase() {}

    /** Like the names the panel creates (SecurityUtils.isValidDbName). */
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_]{3,64}");
    /** How many non-deleted objects the error message lists. */
    static final int LISTED_FAILURES = 5;

    /**
     * The object types, in the order in which they are deleted: tables last, when there are
     * no more views and triggers using them. The name of each type is the SQL word that deletes it.
     */
    enum Kind {
        EVENT("events_dropped",
                "SELECT EVENT_NAME FROM information_schema.EVENTS WHERE EVENT_SCHEMA = ?"),
        TRIGGER("triggers_dropped",
                "SELECT TRIGGER_NAME FROM information_schema.TRIGGERS WHERE TRIGGER_SCHEMA = ?"),
        VIEW("views_dropped",
                "SELECT TABLE_NAME FROM information_schema.VIEWS WHERE TABLE_SCHEMA = ?"),
        PROCEDURE("procedures_dropped",
                "SELECT ROUTINE_NAME FROM information_schema.ROUTINES WHERE ROUTINE_SCHEMA = ? AND ROUTINE_TYPE = 'PROCEDURE'"),
        FUNCTION("functions_dropped",
                "SELECT ROUTINE_NAME FROM information_schema.ROUTINES WHERE ROUTINE_SCHEMA = ? AND ROUTINE_TYPE = 'FUNCTION'"),
        TABLE("tables_dropped",
                "SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA = ? AND TABLE_TYPE = 'BASE TABLE'");

        /** The response field with how many of them were deleted. */
        final String field;
        /** The list of names: the only parameter is the database. */
        final String query;

        Kind(String field, String query) {
            this.field = field;
            this.query = query;
        }
    }

    /** The HTTP status and the JSON body of the response. */
    public record Result(int status, JSONObject body) {}

    // ===================== What lies outside: MySQL and the panel's list =====================

    /** A connection to MySQL, the same one for the whole emptying. */
    interface Session extends AutoCloseable {
        boolean exists(String schema) throws Exception;
        /** The names of the objects of one type in the database. */
        List<String> names(Kind kind, String schema) throws Exception;
        /** A statement without parameters (SET, DROP), with the names already between backticks. */
        void execute(String sql) throws Exception;
    }

    /** Separate so that the tests can replace it. */
    interface Mysql {
        Session open() throws Exception;
    }

    /** The list of the panel's databases (the MySQL databases page). */
    interface Registry {
        /** The MySQL user of the database, or null if the database is not in the list. */
        String owner(String database) throws Exception;
    }

    static Mysql mysql = new SystemMysql();
    static Registry registry = database -> Main.dbManager.mysqlUserOfDatabase(database);

    // ===================== Emptying =====================

    /** The phrase to type to confirm, the same as the one the page shows. */
    static String confirmation(String database, String owner) {
        return "EMPTY DATABASE " + database + " OF USER " + owner;
    }

    /**
     * A MySQL name between backticks, with the inner ones doubled: it stays a name whatever it
     * contains. Object names are chosen by whoever uses the database, and here root deletes them.
     */
    static String quote(String identifier) {
        return "`" + identifier.replace("`", "``") + "`";
    }

    static String dropStatement(Kind kind, String schema, String name) {
        return "DROP " + kind.name() + " IF EXISTS " + quote(schema) + "." + quote(name);
    }

    /**
     * Empties the database, if the confirmation phrase is the right one.
     *
     * @param panelUser the panel user who asks for it, for the log
     */
    public static Result run(String database, String confirmText, String panelUser) {
        if (database == null || database.isEmpty()) return error(400, I18n.tr("server.db.nameRequired"));
        if (!NAME.matcher(database).matches()) return error(400, I18n.tr("server.truncate.badName"));
        if (DeleteDatabase.SYSTEM_DATABASES.contains(database.toLowerCase(Locale.ROOT)))
            return error(403, I18n.tr("server.truncate.systemDb", Map.of("name", database)));

        String owner;
        try {
            owner = registry.owner(database);
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Panel database list unreadable", e);
            return error(500, I18n.tr("server.truncate.listUnreadable"));
        }
        if (owner == null) return error(404, I18n.tr("server.truncate.notInPanel"));
        if (!confirmation(database, owner).equals(confirmText)) return error(400, I18n.tr("server.truncate.badConfirm"));

        String who = printable(panelUser, 64);
        Map<Kind, Integer> dropped = new EnumMap<>(Kind.class);
        List<String> failed = new ArrayList<>(), failedWords = new ArrayList<>();
        int left = 0;
        try (Session s = mysql.open()) {
            if (!s.exists(database))
                return error(404, I18n.tr("server.truncate.notInMysql", Map.of("name", database)));
            // By default a DROP waits up to a year for a table that another connection keeps
            // busy; meanwhile the panel, which serves one request at a time, would not answer.
            s.execute("SET SESSION lock_wait_timeout = 10");
            for (Kind kind : Kind.values()) {
                List<String> names = s.names(kind, database);
                // Without the foreign key checks the order of the tables does not matter.
                boolean noForeignKeys = kind == Kind.TABLE && !names.isEmpty();
                if (noForeignKeys) s.execute("SET FOREIGN_KEY_CHECKS = 0");
                for (String name : names) {
                    try {
                        s.execute(dropStatement(kind, database, name));
                        dropped.merge(kind, 1, Integer::sum);
                    } catch (Exception e) {
                        failed.add(kind.name() + " " + printable(quote(name), 80) + " (" + org.daemoxcp.web.db.MysqlLocal.said(e) + ")");
                        failedWords.add(kind.name() + " " + printable(quote(name), 80) + " (" + printable(e.getMessage(), 160) + ")");
                    }
                }
                if (noForeignKeys) s.execute("SET FOREIGN_KEY_CHECKS = 1");
            }
            for (Kind kind : Kind.values()) left += s.names(kind, database).size();
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Emptying database " + database + " (asked by " + who + ") interrupted: dropped " + dropped, e);
            return new Result(502, counts(dropped).put("success", false)
                    .put("error", I18n.tr("server.truncate.mysqlError", Map.of("error", org.daemoxcp.web.db.MysqlLocal.said(e)))));
        }

        JSONObject body = counts(dropped);
        if (failed.isEmpty() && left == 0) {
            LOGGER.info("Database " + database + " emptied by " + who + ": " + body.getInt("total_dropped")
                    + " objects dropped " + dropped);
            return new Result(200, body.put("success", true));
        }
        if (!failed.isEmpty()) {
            List<String> shown = failed.subList(0, Math.min(failed.size(), LISTED_FAILURES));
            String list = String.join("; ", shown) + (failed.size() > shown.size() ? "; ..." : "");
            LOGGER.warning("Database " + database + " only partly emptied by " + who + ": dropped " + dropped
                    + ", not dropped " + failed.size() + ": " + String.join("; ", failedWords));
            return new Result(502, body.put("success", false)
                    .put("error", I18n.trn("server.truncate.someFailed", failed.size(), Map.of("list", list))));
        }
        // All the DROPs succeeded, but something is still there: someone created it in the meantime.
        LOGGER.warning("Database " + database + " emptied by " + who + ", but " + left + " objects are left");
        return new Result(409, body.put("success", false)
                .put("error", I18n.trn("server.truncate.leftover", left, Map.of())));
    }

    private static JSONObject counts(Map<Kind, Integer> dropped) {
        JSONObject body = new JSONObject();
        int total = 0;
        for (Kind kind : Kind.values()) {
            int n = dropped.getOrDefault(kind, 0);
            body.put(kind.field, n);
            total += n;
        }
        return body.put("total_dropped", total);
    }

    private static Result error(int status, String message) {
        return new Result(status, new JSONObject().put("success", false).put("error", message));
    }

    /** For messages and log: printable ASCII only, and not too long. */
    static String printable(String text, int max) {
        if (text == null) return "";
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < text.length() && i < max; i++) {
            char c = text.charAt(i);
            b.append(c >= 0x20 && c <= 0x7E ? c : '?');
        }
        if (text.length() > max) b.append("...");
        return b.toString();
    }

    // ===================== Real MySQL =====================

    private static final class SystemMysql implements Mysql {

        private static String password() throws Exception {
            // The secrets file alone (the work part has no config table: ROOT-REDUCTION.md stage 2).
            return org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword();
        }

        @Override public Session open() throws Exception {
            Connection c = Main.dbManager.newMysqlRootConnection(password());
            return new Session() {
                @Override public boolean exists(String schema) throws Exception {
                    try (PreparedStatement p = c.prepareStatement(
                            "SELECT 1 FROM information_schema.SCHEMATA WHERE SCHEMA_NAME = ?")) {
                        p.setString(1, schema);
                        try (ResultSet r = p.executeQuery()) { return r.next(); }
                    }
                }

                @Override public List<String> names(Kind kind, String schema) throws Exception {
                    List<String> names = new ArrayList<>();
                    try (PreparedStatement p = c.prepareStatement(kind.query)) {
                        p.setString(1, schema);
                        try (ResultSet r = p.executeQuery()) { while (r.next()) names.add(r.getString(1)); }
                    }
                    return names;
                }

                @Override public void execute(String sql) throws Exception {
                    try (Statement st = c.createStatement()) {
                        // Without the JDBC sequences ({fn ...}, {d ...}): names between backticks stay as they are.
                        st.setEscapeProcessing(false);
                        st.execute(sql);
                    }
                }

                @Override public void close() throws Exception {
                    c.close();
                }
            };
        }
    }
}
