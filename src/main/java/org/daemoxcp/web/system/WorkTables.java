package org.daemoxcp.web.system;

import org.daemoxcp.web.db.DatabaseManager;
import org.json.JSONArray;
import org.json.JSONObject;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * The panel's tables that move to the work part (ROOT-REDUCTION.md: stage 1 cf_accounts, stage 2 mysql_users).
 *
 * <p>The root part never opens the work part's database (ROOT-REDUCTION.md 3.5: root opening SQLite in a folder another
 * user writes follows a planted -shm or -wal link and gives the target to that user). So a table travels over the
 * socket: the root part sends its rows as they are stored (secrets still encrypted with the data key, which the work
 * part has too); the work part writes them with their ids in one transaction and answers with every row it holds; only
 * when every row of the root part's is there, the same, does the root part drop its table. Afterwards the root part's
 * readers ask the work part for the rows, and check every one as a value from outside.
 */
public final class WorkTables {

    private WorkTables() {}

    /**
     * A table that moves: its name, its columns (the first is the integer id, the last ones may be dates, empty meaning
     * no date), how many of the last columns are dates, the work part's way to create it, and the shape of a row.
     */
    public record Table(String name, List<String> columns, int dates, java.util.function.Consumer<DatabaseManager> ensure,
                        Predicate<JSONObject> valid) {}

    static final Pattern TEXT = Pattern.compile("[\\x20-\\x7E]{0,200}");
    static final Pattern DATE = Pattern.compile("[0-9 :T.+-]{0,40}");
    /** An id as a stored row has it. */
    static boolean validId(JSONObject r) {
        return r != null && r.opt("id") instanceof Number n && n.longValue() >= 1 && n.longValue() <= Integer.MAX_VALUE;
    }

    public static final Table CF_ACCOUNTS = new Table("cf_accounts",
            List.of("id", "label", "email", "api_token", "verified_at", "created_at"), 2,
            DatabaseManager::ensureCloudflareTable, WorkCloudflare::validRow);

    private static final Pattern MYSQL_NAME = Pattern.compile("[A-Za-z0-9_$]{1,64}");
    /** Encrypted (DataCrypto: "v1:" and base64) or, written before the encryption, a password of printable ASCII. */
    private static final Pattern SECRET = Pattern.compile("v1:[A-Za-z0-9+/=]{20,1000}|[\\x21-\\x7E]{1,128}");
    private static final Pattern DESCRIPTION = Pattern.compile("[\\x20-\\x7E\\u00A0-\\uFFFF]{0,500}");

    /** A mysql_users row as root accepts it from the work part. Pure. */
    static boolean validMysqlUser(JSONObject r) {
        return validId(r)
                && MYSQL_NAME.matcher(r.optString("username", "")).matches()
                && SECRET.matcher(r.optString("password", "")).matches()
                && MYSQL_NAME.matcher(r.optString("database_name", "")).matches()
                && DESCRIPTION.matcher(r.optString("description", "")).matches()
                && (r.optString("site", "").isEmpty() || org.daemoxcp.web.security.SafeNames.site(r.optString("site", "")))
                && DATE.matcher(r.optString("created_at", "")).matches();
    }

    /** Its site (MYSQL-ACCOUNT-CERTS.md stage 2) before the date: the last columns are the dates. */
    public static final Table MYSQL_USERS = new Table("mysql_users",
            List.of("id", "username", "password", "database_name", "description", "site", "created_at"), 1,
            DatabaseManager::ensureMysqlUsersTable, WorkTables::validMysqlUser);

    // Stage 4: Kafka's connectors (their descriptions) and presets.
    private static final Pattern CONNECTOR = Pattern.compile("[A-Za-z0-9._-]{1,128}");
    private static final Pattern PREFIX = Pattern.compile("[A-Za-z0-9._-]{0,128}");
    private static final Pattern DB_OR_EMPTY = Pattern.compile("[A-Za-z0-9_$]{0,64}");
    private static final Pattern NUMBER = Pattern.compile("-?[0-9]{0,12}");
    private static final Pattern PRINTABLE = Pattern.compile("[\\x20-\\x7E]{0,1000}");

    /** A kafka_connectors row as root accepts it from the work part. Pure. */
    static boolean validKafkaConnector(JSONObject r) {
        return validId(r)
                && CONNECTOR.matcher(r.optString("connector_name", "")).matches()
                && DESCRIPTION.matcher(r.optString("description", "")).matches()
                && PREFIX.matcher(r.optString("topic_prefix", "")).matches()
                && DB_OR_EMPTY.matcher(r.optString("database_name", "")).matches()
                && DATE.matcher(r.optString("created_at", "")).matches();
    }

    /** The same, for the work part's checks of what root sends it (Main's internal calls). */
    public static boolean validKafkaConnectorRow(JSONObject r) { return validKafkaConnector(r); }

    static final List<String> PRESET_NUMBERS = List.of("max_request_size", "buffer_memory", "batch_size",
            "heartbeat_interval", "poll_interval", "include_schema_changes");

    static final List<String> PRESET_TABLE_LISTS = List.of("table_include_list", "table_exclude_list");
    /** The longest table list of a preset, the page's too (KafkaPresets): 64 KiB. */
    public static final int MAX_TABLE_LIST = 64 * 1024;

    /**
     * A kafka_presets row as root accepts it from the work part: no control character anywhere (the values go into a
     * connector's configuration and its secrets file, where a line break would add a line), the password encrypted or
     * of printable ASCII, the numbers numbers. The table lists as long as the page keeps them
     * ({@link #MAX_TABLE_LIST}), not 1000 characters: a preset of FreeBSD Web Panel naming 101 tables in 1621
     * characters made the move refuse the whole table, and the update of a real server went back (20/12/2026). Their
     * shape is checked again where a connector is made from the preset (KafkaPresets.connectorError). Pure.
     */
    static boolean validKafkaPreset(JSONObject r) {
        // A preset's name as the page lets one write it (spaces too: "panel check preset"), never a control character.
        String name = r.optString("preset_name", "");
        if (!validId(r) || name.isEmpty() || !DESCRIPTION.matcher(name).matches() || name.length() > 200) return false;
        if (!DESCRIPTION.matcher(r.optString("description", "")).matches()) return false;
        String pw = r.optString("db_password", "");
        if (!pw.isEmpty() && !SECRET.matcher(pw).matches()) return false;
        for (String c : KAFKA_PRESETS_COLUMNS) {
            if (c.equals("id") || c.equals("preset_name") || c.equals("description") || c.equals("db_password")) continue;
            String v = r.optString(c, "");
            if (PRESET_TABLE_LISTS.contains(c)) {
                if (!printable(v, MAX_TABLE_LIST)) return false;
                continue;
            }
            if (PRESET_NUMBERS.contains(c) ? !NUMBER.matcher(v).matches()
                    : c.endsWith("_at") ? !DATE.matcher(v).matches() : !PRINTABLE.matcher(v).matches()) return false;
        }
        return true;
    }

    /** At most {@code max} characters, each printable ASCII (from space to tilde). Pure. */
    static boolean printable(String v, int max) {
        if (v.length() > max) return false;
        for (int i = 0; i < v.length(); i++) if (v.charAt(i) < 0x20 || v.charAt(i) > 0x7E) return false;
        return true;
    }

    static final List<String> KAFKA_PRESETS_COLUMNS = List.of("id", "preset_name", "description", "conn_type", "base_name",
            "db_host", "db_port", "db_user", "db_password", "db_name", "topic_prefix", "ssl_mode", "snapshot_mode",
            "max_request_size", "buffer_memory", "batch_size", "table_include_list", "table_exclude_list",
            "heartbeat_interval", "poll_interval", "include_schema_changes", "created_at", "updated_at");

    public static final Table KAFKA_CONNECTORS = new Table("kafka_connectors",
            List.of("id", "connector_name", "description", "topic_prefix", "database_name", "created_at"), 1,
            DatabaseManager::ensureKafkaTables, WorkTables::validKafkaConnector);

    public static final Table KAFKA_PRESETS = new Table("kafka_presets", KAFKA_PRESETS_COLUMNS, 2,
            DatabaseManager::ensureKafkaTables, WorkTables::validKafkaPreset);

    /** The tables moved so far, in the order they move; the internal calls accept only these. */
    public static final List<Table> MOVED = List.of(CF_ACCOUNTS, MYSQL_USERS, KAFKA_CONNECTORS, KAFKA_PRESETS);

    static Table byName(String name) {
        for (Table t : MOVED) if (t.name().equals(name)) return t;
        throw new IllegalArgumentException("not a moved table: " + name);
    }

    /** True if this database has the table. */
    public static boolean here(Connection c, String table) {
        try (ResultSet rs = c.getMetaData().getTables(null, null, table, null)) {
            return rs.next();
        } catch (SQLException | RuntimeException e) {
            return false;
        }
    }

    /** The rows of a table as they are stored, by id. */
    static JSONArray rowsOf(Connection c, Table t) throws SQLException {
        JSONArray rows = new JSONArray();
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT " + String.join(", ", t.columns()) + " FROM " + t.name() + " ORDER BY id")) {
            while (rs.next()) {
                JSONObject r = new JSONObject().put("id", rs.getInt(1));
                for (int i = 1; i < t.columns().size(); i++) {
                    String v = rs.getString(i + 1);
                    r.put(t.columns().get(i), v == null ? "" : v);
                }
                rows.put(r);
            }
        }
        return rows;
    }

    // ===================== The work part =====================

    /**
     * Internal call "rows": every row of a moved table, as stored. Never the Cloudflare accounts': since stage 6b of
     * SITES-OUT-OF-ROOT.md root reads no account, so their tokens (encrypted) never go back to it (an exception: a 500,
     * nothing said).
     */
    public static JSONObject rows(JSONObject args) throws SQLException {
        Table t = byName(args.optString("table", ""));
        if (t == CF_ACCOUNTS) throw new IllegalArgumentException("the Cloudflare accounts stay in the work part");
        DatabaseManager db = org.daemoxcp.web.Main.dbManager;
        t.ensure().accept(db);
        return new JSONObject().put("rows", rowsOf(db.get_connection(), t));
    }

    /**
     * Internal call "import_rows": the root part's rows of a table, written with their ids in one transaction; a row
     * whose id is already here is left as it is (a move interrupted after the write, sent again). The answer is every
     * row here, as stored. A row that is not of the table's shape refuses the whole import.
     */
    public static JSONObject importRows(JSONObject args) throws SQLException {
        Table t = byName(args.optString("table", ""));
        DatabaseManager db = org.daemoxcp.web.Main.dbManager;
        t.ensure().accept(db);
        Connection c = db.get_connection();
        JSONArray in = args.optJSONArray("rows");
        boolean auto = c.getAutoCommit();
        c.setAutoCommit(false);
        try {
            int written = 0;
            if (in != null) {
                for (int i = 0; i < in.length(); i++) {
                    JSONObject r = in.optJSONObject(i);
                    if (!t.valid().test(r)) throw new SQLException("row " + i + " is not a row of " + t.name());
                    written += insert(c, t, r);
                }
            }
            c.commit();
            return new JSONObject().put("written", written).put("rows", rowsOf(c, t));
        } catch (SQLException | RuntimeException e) {
            c.rollback();
            throw e;
        } finally {
            c.setAutoCommit(auto);
        }
    }

    /** A checked row written with its id, unless its id is there already: how many were written. */
    private static int insert(Connection c, Table t, JSONObject r) throws SQLException {
        String marks = String.join(", ", java.util.Collections.nCopies(t.columns().size(), "?"));
        try (PreparedStatement p = c.prepareStatement("INSERT OR IGNORE INTO " + t.name()
                + " (" + String.join(", ", t.columns()) + ") VALUES (" + marks + ")")) {
            p.setInt(1, r.getInt("id"));
            int n = t.columns().size();
            for (int k = 1; k < n; k++) {
                String v = r.optString(t.columns().get(k), "");
                // The dates as they were: empty is no date (NULL), never the time of the move.
                if (v.isEmpty() && k >= n - t.dates()) p.setNull(k + 1, java.sql.Types.VARCHAR);
                else p.setString(k + 1, v);
            }
            return p.executeUpdate();
        }
    }

    /**
     * The panel's list of the MySQL users follows MySQL (MysqlReinstall): the rows of now kept under the name
     * {@code keep}, as they are stored (the passwords encrypted), then those kept under {@code back} put back, or none.
     * All in one transaction; asked twice with the same name it is done once.
     */
    public static JSONObject swapMysqlUsers(JSONObject args) throws SQLException {
        String keep = args.optString("keep", ""), back = args.optString("back", "");
        if (!MysqlReinstall.validSuffix(keep) || !back.isEmpty() && !MysqlReinstall.validSuffix(back)) throw new IllegalArgumentException("not a name of a MySQL set aside");
        DatabaseManager db = org.daemoxcp.web.Main.dbManager;
        MYSQL_USERS.ensure().accept(db);
        Connection c = db.get_connection();
        boolean auto = c.getAutoCommit();
        c.setAutoCommit(false);
        try {
            try (java.sql.Statement st = c.createStatement()) {
                st.executeUpdate("CREATE TABLE IF NOT EXISTS mysql_users_kept (name TEXT PRIMARY KEY, users TEXT NOT NULL)");
            }
            JSONArray now = rowsOf(c, MYSQL_USERS);
            int kept;
            try (PreparedStatement p = c.prepareStatement("INSERT OR IGNORE INTO mysql_users_kept (name, users) VALUES (?, ?)")) {
                p.setString(1, keep);
                p.setString(2, now.toString());
                kept = p.executeUpdate();
            }
            int put = 0;
            if (kept == 1) {
                try (java.sql.Statement st = c.createStatement()) {
                    st.executeUpdate("DELETE FROM mysql_users");
                }
                if (!back.isEmpty()) {
                    try (PreparedStatement p = c.prepareStatement("SELECT users FROM mysql_users_kept WHERE name = ?")) {
                        p.setString(1, back);
                        try (java.sql.ResultSet rs = p.executeQuery()) {
                            JSONArray rows = rs.next() ? new JSONArray(rs.getString(1)) : new JSONArray();
                            for (int i = 0; i < rows.length(); i++)
                                if (validMysqlUser(rows.optJSONObject(i))) put += insert(c, MYSQL_USERS, rows.getJSONObject(i));
                        }
                    }
                    try (PreparedStatement p = c.prepareStatement("DELETE FROM mysql_users_kept WHERE name = ?")) {
                        p.setString(1, back);
                        p.executeUpdate();
                    }
                }
            }
            c.commit();
            return new JSONObject().put("kept", kept == 1 ? now.length() : 0).put("back", put);
        } catch (SQLException | RuntimeException e) {
            c.rollback();
            throw e;
        } finally {
            c.setAutoCommit(auto);
        }
    }

    // ===================== The root part =====================

    /**
     * The move, if the root part still has the table. What was done for the log, or null when there was nothing to do.
     * {@code call} is the internal call "import_rows" to the work part (null: it did not answer). {@code prepare} gives an
     * old table its missing columns first, so that it moves whole.
     */
    public static String moveIfHere(DatabaseManager db, Table t, java.util.function.Consumer<DatabaseManager> prepare,
                                    Function<JSONObject, JSONObject> call) {
        if (!here(db.get_connection(), t.name())) return null;
        JSONArray mine;
        try {
            if (prepare != null) prepare.accept(db);
            mine = rowsOf(db.get_connection(), t);
        } catch (SQLException e) {
            return "NOT moved: " + t.name() + " could not be read here (" + e.getMessage() + ")";
        }
        JSONObject answer = call.apply(new JSONObject().put("table", t.name()).put("rows", mine));
        if (answer == null) return "NOT moved: the work part did not answer or refused the rows (its log, panel-work.log, says why); "
                + t.name() + " stays here for now";
        String missing = missing(t, mine, answer.optJSONArray("rows"));
        if (missing != null) return "NOT moved: " + missing + "; " + t.name() + " stays here for now";
        try (Statement st = db.get_connection().createStatement()) {
            st.executeUpdate("DROP TABLE " + t.name());
        } catch (SQLException e) {
            return "NOT finished: the work part has the " + mine.length() + " rows of " + t.name() + ", but the copy here could"
                    + " not be dropped (" + e.getMessage() + ")";
        }
        return "DONE: " + t.name() + " moved to the work part's database (" + mine.length() + " row" + (mine.length() == 1 ? "" : "s")
                + "), and dropped here";
    }

    /** Null if every row of {@code mine} is among {@code theirs}, the same; otherwise which is not. Pure. */
    static String missing(Table t, JSONArray mine, JSONArray theirs) {
        if (theirs == null) return "the work part sent no rows";
        Map<Integer, JSONObject> byId = new HashMap<>();
        for (int i = 0; i < theirs.length(); i++) {
            JSONObject r = theirs.optJSONObject(i);
            if (r != null) byId.put(r.optInt("id", -1), r);
        }
        for (int i = 0; i < mine.length(); i++) {
            JSONObject m = mine.getJSONObject(i);
            JSONObject th = byId.get(m.getInt("id"));
            if (th == null) return t.name() + " row " + m.getInt("id") + " is not in the work part's database";
            for (int k = 1; k < t.columns().size(); k++) {
                String col = t.columns().get(k);
                if (!m.optString(col, "").equals(th.optString(col, "")))
                    return t.name() + " row " + m.getInt("id") + " differs in the work part's database (" + col + ")";
            }
        }
        return null;
    }

    /**
     * The root part's readers once a table has moved: the rows from the work part, each checked; a row that is not of
     * the table's shape is left out. Null when the work part is not available: the caller says so, nothing falls back.
     */
    public static JSONArray fromWorkPart(Table t) {
        // In the first seconds after a start the work part is still starting: wait for it, as a reader of the table
        // before the move would have found it at once.
        WorkPart.awaitStarted(java.time.Duration.ofSeconds(WorkPart.ANSWER_SECONDS + 10));
        JSONArray rows;
        try {
            rows = WorkPart.call("rows", new JSONObject().put("table", t.name()), 15).optJSONArray("rows");
        } catch (java.io.IOException e) {
            java.util.logging.Logger.getLogger(WorkTables.class.getName()).warning("[WorkTables] " + t.name() + " not read: " + e.getMessage());
            return null;
        }
        return validRows(t, rows);
    }

    /** The rows of the table's shape; one that is not is left out, and said. Pure but for the log. */
    static JSONArray validRows(Table t, JSONArray rows) {
        JSONArray ok = new JSONArray();
        if (rows == null) return ok;
        for (int i = 0; i < rows.length(); i++) {
            JSONObject r = rows.optJSONObject(i);
            if (t.valid().test(r)) ok.put(r);
            else java.util.logging.Logger.getLogger(WorkTables.class.getName()).warning("[WorkTables] a row of " + t.name()
                    + " from the work part is not of its shape: left out");
        }
        return ok;
    }
}
