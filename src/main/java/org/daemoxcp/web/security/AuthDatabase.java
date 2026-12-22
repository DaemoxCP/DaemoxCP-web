package org.daemoxcp.web.security;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;

/**
 * The sign-in's own database, {@code database/auth/auth.db} (26/11/2026, stage 1 of PRIVILEGE-SEPARATION.md): the
 * administrators, their passkeys and the four tables of one-time codes. Everything else (the configuration, the
 * settings, the sites' MySQL users, Cloudflare's accounts, Kafka's connectors, the audit log) stays in
 * {@code database/daemoxcp-web.db}.
 *
 * <p>Why two files: with the privilege separation the web part, which runs without root, writes the sign-in's tables,
 * and must not be able to write what the root part puts into commands and configuration files. SQLite's permissions
 * are a file's: two files, two owners. Measured on the VM: when root writes a database owned by another user, the
 * {@code -wal} and {@code -shm} files it creates are that user's (SQLite gives them the database's owner), so root
 * (the console's access code, the migrations) can write auth.db without taking it away from the web part. And it is
 * in a folder of its own: SQLite makes those two files next to the database, so whoever writes auth.db must be able to
 * write in its folder, and in database/ it could also replace the panel's database.
 *
 * <p>Since stage 6 (27/11/2026) the sign-in is the root part's, and so is auth.db: root:wheel 0600 in a 0700 folder,
 * set at every start (PanelSeparation). It stays a file of its own, so that a later way back to stage 5 finds it.
 *
 * <p>The tables of an earlier version, in daemoxcp-web.db, move here at the first start: copied with their schema and
 * their indexes, counted, and only then dropped there. A start interrupted between the copy and the drop finds the
 * tables in both files with the same rows and finishes; with different rows it keeps both, uses this one, and says it
 * in the log: nothing is lost.
 */
public final class AuthDatabase {

    private static final Logger LOGGER = Logger.getLogger(AuthDatabase.class.getName());

    /** In a folder of its own inside the panel's database folder, relative to the panel's folder as that one. */
    public static final String FILE = "database/auth/auth.db";
    static final String PANEL_FILE = "database/daemoxcp-web.db";

    /** The sign-in's tables, parents first. */
    public static final List<String> TABLES = List.of("panel_admin", "passkeys", "login_code_email", "login_code_console",
            "step_up_code_email", "email_change_code");

    /** The files; the tests move them. */
    static String file = FILE, panelFile = PANEL_FILE;

    private static Connection shared;
    /**
     * The web part of the privilege separation. Since stage 6 (27/11/2026) it has no sign-in database at all: the root
     * part signs in, keeps the sessions and writes administrators, passkeys and codes, and auth.db is root's. Opening it
     * here is refused, so a piece of the web part that still reached for it fails at once.
     */
    public static volatile boolean webPart = false;

    private AuthDatabase() {}

    /**
     * The one connection to auth.db, as the panel's database has one (DatabaseManager): opened, with its tables and
     * the move from the panel's database done, at the first use.
     */
    public static synchronized Connection connection() {
        if (webPart) throw new IllegalStateException("the web part has no sign-in database: the root part signs in");
        try {
            if (shared == null || shared.isClosed()) {
                shared = open();
                prepare(shared);
            }
            return shared;
        } catch (SQLException e) {
            throw new IllegalStateException("The sign-in database " + file + " cannot be opened: " + e.getMessage(), e);
        }
    }

    /** Closes the shared connection (at shutdown, and in the tests). */
    public static synchronized void close() {
        try {
            if (shared != null) shared.close();
        } catch (SQLException ignored) {
            // closing anyway
        }
        shared = null;
    }

    static Connection open() throws SQLException {
        // Born readable by its owner only, like the panel's database: SQLite gives its -wal and -shm files the same mode.
        java.nio.file.Path p = java.nio.file.Path.of(file);
        try {
            java.nio.file.Path folder = p.toAbsolutePath().getParent();
            if (!java.nio.file.Files.exists(folder, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                java.nio.file.Files.createDirectory(folder, java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                        java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")));
            if (!java.nio.file.Files.exists(p, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                java.nio.file.Files.createFile(p, java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                        java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")));
        } catch (java.io.IOException e) {
            throw new SQLException("cannot create " + file + ": " + e.getMessage(), e);
        }
        Connection c = DriverManager.getConnection("jdbc:sqlite:" + file);
        try (Statement st = c.createStatement()) {
            // As the panel's database: WAL, so a reader never blocks a writer, and a wait instead of an error.
            st.execute("PRAGMA journal_mode=WAL");
            st.execute("PRAGMA busy_timeout=5000");
        }
        return c;
    }

    /** The tables of an earlier version moved here, then the base tables that are still missing. */
    static void prepare(Connection auth) throws SQLException {
        moveFromPanelDatabase(auth);
        try (Statement st = auth.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS panel_admin (id INTEGER PRIMARY KEY AUTOINCREMENT,"
                    + "username TEXT NOT NULL UNIQUE, password_hash TEXT NOT NULL, totp_secret TEXT,"
                    + "totp_enabled INTEGER DEFAULT 0, theme TEXT DEFAULT 'auto',"
                    + "created_at DATETIME DEFAULT CURRENT_TIMESTAMP, updated_at DATETIME DEFAULT CURRENT_TIMESTAMP)");
            st.execute("CREATE TABLE IF NOT EXISTS passkeys (id INTEGER PRIMARY KEY AUTOINCREMENT, admin_id INTEGER NOT NULL,"
                    + "credential_id TEXT NOT NULL UNIQUE, public_key_cose TEXT NOT NULL, sign_count INTEGER DEFAULT 0, name TEXT,"
                    + "created_at DATETIME DEFAULT CURRENT_TIMESTAMP, last_used_at DATETIME,"
                    + "FOREIGN KEY (admin_id) REFERENCES panel_admin(id) ON DELETE CASCADE)");
        }
        // The language chosen by the administrator (it, en; empty until they choose: the browser decides).
        try (Statement st = auth.createStatement()) {
            st.execute("ALTER TABLE panel_admin ADD COLUMN language TEXT");
        } catch (SQLException ignored) {
            // the column is already there
        }
        // The other columns, the code tables and the indexes: AuthStore.migrate, on this database.
    }

    /**
     * The sign-in's tables still in the panel's database: copied here when missing, then dropped there when both
     * files have the same rows. Returns what it did, one line per table (empty: nothing to do).
     */
    static List<String> moveFromPanelDatabase(Connection auth) throws SQLException {
        List<String> done = new ArrayList<>();
        if (!new java.io.File(panelFile).isFile()) return done;
        List<String> toDrop = new ArrayList<>();
        try (PreparedStatement attach = auth.prepareStatement("ATTACH DATABASE ? AS panel")) {
            attach.setString(1, panelFile);
            attach.execute();
        }
        try {
            for (String t : TABLES) {
                if (!exists(auth, "panel", t)) continue;
                if (!exists(auth, "main", t)) {
                    boolean auto = auth.getAutoCommit();
                    auth.setAutoCommit(false);
                    try (Statement st = auth.createStatement()) {
                        st.execute(schema(auth, "table", t).get(0));
                        st.executeUpdate("INSERT INTO main." + t + " SELECT * FROM panel." + t);
                        for (String index : schema(auth, "index", t)) st.execute(index);
                        auth.commit();
                    } catch (SQLException e) {
                        auth.rollback();
                        throw e;
                    } finally {
                        auth.setAutoCommit(auto);
                    }
                    done.add(t + ": copied");
                }
                long here = count(auth, "main", t), there = count(auth, "panel", t);
                if (here == there) {
                    toDrop.add(t);
                } else {
                    LOGGER.warning("[AuthDatabase] " + t + " has " + here + " rows in " + file + " and " + there + " in "
                            + panelFile + ": both kept, the sign-in uses " + file);
                }
            }
        } finally {
            try (Statement st = auth.createStatement()) { st.execute("DETACH DATABASE panel"); }
        }
        if (toDrop.isEmpty()) return done;
        // The drop on the panel's database, in one transaction: children before parents.
        try (Connection panel = DriverManager.getConnection("jdbc:sqlite:" + panelFile)) {
            try (Statement st = panel.createStatement()) { st.execute("PRAGMA busy_timeout=5000"); }
            panel.setAutoCommit(false);
            try (Statement st = panel.createStatement()) {
                for (int i = TABLES.size() - 1; i >= 0; i--)
                    if (toDrop.contains(TABLES.get(i))) st.execute("DROP TABLE " + TABLES.get(i));
                panel.commit();
            } catch (SQLException e) {
                panel.rollback();
                throw e;
            }
        }
        for (String t : toDrop) done.add(t + ": moved");
        LOGGER.info("[AuthDatabase] DONE: the sign-in's tables are in " + file + ": " + String.join(", ", done));
        return done;
    }

    /** The CREATE statements of a table, or of its indexes, as the panel's database keeps them. */
    private static List<String> schema(Connection auth, String type, String table) throws SQLException {
        List<String> out = new ArrayList<>();
        try (PreparedStatement p = auth.prepareStatement(
                "SELECT sql FROM panel.sqlite_master WHERE type = ? AND tbl_name = ? AND sql IS NOT NULL ORDER BY name")) {
            p.setString(1, type);
            p.setString(2, table);
            try (ResultSet r = p.executeQuery()) {
                while (r.next()) out.add(r.getString(1));
            }
        }
        return out;
    }

    private static boolean exists(Connection c, String schema, String table) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("SELECT 1 FROM " + schema + ".sqlite_master WHERE type = 'table' AND name = ?")) {
            p.setString(1, table);
            try (ResultSet r = p.executeQuery()) { return r.next(); }
        }
    }

    private static long count(Connection c, String schema, String table) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet r = st.executeQuery("SELECT count(*) FROM " + schema + "." + table)) {
            return r.next() ? r.getLong(1) : -1;
        }
    }

    /** For the tests: points at other files and forgets the connection. */
    static synchronized void useFiles(String auth, String panel) {
        close();
        file = auth;
        panelFile = panel;
    }
}
