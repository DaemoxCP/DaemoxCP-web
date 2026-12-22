package org.daemoxcp.web.system;

import org.daemoxcp.web.db.DatabaseManager;
import org.json.JSONArray;
import org.json.JSONObject;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * The Cloudflare accounts move to the work part (29/11/2026, stage 1 of ROOT-REDUCTION.md).
 *
 * <p>The root part never opens the work part's database: measured on the VM, root opening a SQLite database in a folder
 * another user writes follows a {@code -shm} or {@code -wal} that user planted as a link, writes the target and gives it
 * to that user (ROOT-REDUCTION.md 3.5). So the rows travel over the socket: the root part sends its table's rows as they
 * are stored (the tokens still encrypted with the data key, which the work part has too), the work part writes them in
 * one transaction and answers with what it holds, and only when every row of the root part's is there, the same, is the
 * root part's table dropped. Root then reads no account at all: whatever needs Cloudflare (a site's records, an ACME
 * order's TXT records) asks the work part to do it (CloudflareDns, SITES-OUT-OF-ROOT.md stage 6b); until 05/12/2026 root
 * asked for the accounts here and used their tokens itself.
 */
public final class WorkCloudflare {

    private WorkCloudflare() {}

    static final String[] COLUMNS = {"id", "label", "email", "api_token", "verified_at", "created_at"};

    // A row as the work part accepts it from the root part's move: checked field by field, a row that fails is refused.
    private static final Pattern TEXT = Pattern.compile("[\\x20-\\x7E]{0,200}");
    private static final Pattern EMAIL = Pattern.compile("[\\x21-\\x7E]{0,254}");
    /** Encrypted (DataCrypto: "v1:" and base64) or, written before the encryption, a Cloudflare token's characters. */
    private static final Pattern TOKEN = Pattern.compile("v1:[A-Za-z0-9+/=]{20,1000}|[A-Za-z0-9_-]{20,200}");
    private static final Pattern DATE = Pattern.compile("[0-9 :T.+-]{0,40}");

    /** True if the row has the shape of a stored account. Pure. */
    static boolean validRow(JSONObject r) {
        if (r == null) return false;
        Object id = r.opt("id");
        if (!(id instanceof Number n) || n.longValue() < 1 || n.longValue() > Integer.MAX_VALUE) return false;
        return TEXT.matcher(r.optString("label", "")).matches()
                && EMAIL.matcher(r.optString("email", "")).matches()
                && TOKEN.matcher(r.optString("api_token", "")).matches()
                && DATE.matcher(r.optString("verified_at", "")).matches()
                && DATE.matcher(r.optString("created_at", "")).matches();
    }

    /** The rows of a cf_accounts table as they are stored, by id. */
    static JSONArray rowsOf(Connection c) throws SQLException {
        return WorkTables.rowsOf(c, WorkTables.CF_ACCOUNTS);
    }

    // ===================== The work part (WorkTables, which every moved table shares) =====================

    /** The root part's rows, written with their ids (WorkTables.importRows). */
    public static JSONObject importRows(JSONObject args) throws SQLException {
        JSONObject a = new JSONObject(args.toString());
        if (!a.has("table")) a.put("table", WorkTables.CF_ACCOUNTS.name());
        return WorkTables.importRows(a);
    }

    // ===================== The root part =====================

    /** The move, if the root part still has the table (WorkTables.moveIfHere). */
    public static String moveIfHere(DatabaseManager db, Function<JSONObject, JSONObject> call) {
        return WorkTables.moveIfHere(db, WorkTables.CF_ACCOUNTS, DatabaseManager::ensureCloudflareTable, call);
    }

    /** Null if every row of {@code mine} is among {@code theirs}, the same; otherwise which is not. Pure. */
    static String missing(JSONArray mine, JSONArray theirs) {
        return WorkTables.missing(WorkTables.CF_ACCOUNTS, mine, theirs);
    }
}
