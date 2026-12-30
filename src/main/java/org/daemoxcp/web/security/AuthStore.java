package org.daemoxcp.web.security;

import com.yubico.webauthn.data.AttestationObject;
import com.yubico.webauthn.data.AttestedCredentialData;
import com.yubico.webauthn.data.ByteArray;

import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The database of the passwordless login: administrators, passkeys and one-time codes.
 *
 *  - no password and no password hash: the password_hash column stays (SQLite does not
 *    drop a NOT NULL) but it is always "";
 *  - the administrator's email is encrypted (DataCrypto) and is looked up only by its blind index;
 *  - every code flow has its own table, and the database holds only the HMAC fingerprint of the code;
 *  - dates are in UTC, DATETIME columns, text "yyyy-MM-dd HH:mm:ss";
 *  - only PreparedStatement: the statements are constants, the values are parameters;
 *  - every administrator has a role, and the role grants named permissions (may).
 */
public final class AuthStore {

    private static final Logger LOGGER = Logger.getLogger(AuthStore.class.getName());
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final DateTimeFormatter UTC = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC);

    /**
     * The sign-in's database (AuthDatabase, auth.db): administrators, passkeys, one-time codes. Since 26/11/2026 they
     * are no longer in the panel's database, which the web part of the privilege separation must not write.
     */
    static Supplier<Connection> connection = AuthDatabase::connection;
    /** The panel's database: the audit log and the old config table, which stay there. */
    static Supplier<Connection> panelConnection = () -> org.daemoxcp.web.Main.dbManager.get_connection();

    private AuthStore() {}

    public static String utc(Instant i) { return UTC.format(i); }

    private static Connection db() { return connection.get(); }

    private static Connection panelDb() { return panelConnection.get(); }

    // ===================== Roles and permissions =====================

    /**
     * What each role can do. Routes ask for a permission by name (Access), never for a role
     * level: a new role, or one with one more permission, is written only here.
     *
     *  - "x.view": see the pages and the states of that area, without changing anything;
     *  - "x.manage": change. The file manager and the backups are always "manage": the sites' files
     *    contain passwords (wp-config.php, .env), and reading them is as good as having them;
     *  - system.manage (updates, restart, root cron), settings.manage and admins.manage
     *    belong only to the superadmin: whoever has them can give themselves any other permission.
     */
    private static final Map<String, Set<String>> PERMISSIONS;
    static {
        Set<String> viewer = Set.of("home.view", "sites.view", "databases.view", "services.view", "system.view", "account.self");
        Set<String> operator = union(viewer, Set.of("files.manage", "databases.manage"));
        Set<String> admin = union(operator, Set.of("sites.manage", "services.manage"));
        Set<String> superadmin = union(admin, Set.of("system.manage", "settings.manage", "admins.manage"));
        Map<String, Set<String>> m = new LinkedHashMap<>();
        m.put("superadmin", superadmin);
        m.put("admin", admin);
        m.put("operator", operator);
        m.put("viewer", viewer);
        PERMISSIONS = java.util.Collections.unmodifiableMap(m);
    }

    /** The roles, from the broadest to the narrowest (the order the pages use). */
    public static final List<String> ROLES = List.copyOf(PERMISSIONS.keySet());

    /** Every permission that some role grants: routes can ask only for one of these. */
    public static final Set<String> ALL_PERMISSIONS = PERMISSIONS.get("superadmin");

    private static Set<String> union(Set<String> a, Set<String> b) {
        Set<String> u = new java.util.HashSet<>(a);
        u.addAll(b);
        return Set.copyOf(u);
    }

    /** True if the administrator has the permission. An unknown role has none. */
    public static boolean may(Admin admin, String permission) {
        return admin != null && permission != null && permissionsOf(admin.role()).contains(permission);
    }

    public static Set<String> permissionsOf(String role) {
        return role == null ? Set.of() : PERMISSIONS.getOrDefault(role, Set.of());
    }

    // ===================== Schema and migration =====================

    /** To be called at startup, after ensureAuthTablesExist. It can be repeated: every step checks. */
    public static void migrate() {
        PanelSecrets.ensureKeys();
        String[] steps = {
            "ALTER TABLE panel_admin ADD COLUMN email_enc TEXT",
            "ALTER TABLE panel_admin ADD COLUMN email_index TEXT",
            "ALTER TABLE panel_admin ADD COLUMN user_handle TEXT",
            "ALTER TABLE passkeys ADD COLUMN user_handle TEXT",
            "ALTER TABLE passkeys ADD COLUMN rp_id TEXT",
            "ALTER TABLE panel_admin ADD COLUMN role TEXT",
            "ALTER TABLE panel_admin ADD COLUMN last_login DATETIME",
        };
        for (String s : steps) {
            try (Statement st = db().createStatement()) { st.executeUpdate(s); }
            catch (SQLException ignored) { /* the column is already there */ }
        }
        String[] tables = {
            "CREATE UNIQUE INDEX IF NOT EXISTS panel_admin_email_index ON panel_admin(email_index)",
            "CREATE UNIQUE INDEX IF NOT EXISTS panel_admin_user_handle ON panel_admin(user_handle)",
            "CREATE TABLE IF NOT EXISTS login_code_email (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, admin_id INTEGER NOT NULL, code_hash TEXT NOT NULL," +
                "created_at DATETIME NOT NULL, expires_at DATETIME NOT NULL, attempts INTEGER NOT NULL DEFAULT 0," +
                "used_at DATETIME, FOREIGN KEY (admin_id) REFERENCES panel_admin(id) ON DELETE CASCADE)",
            "CREATE TABLE IF NOT EXISTS login_code_console (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, admin_id INTEGER NOT NULL, code_hash TEXT NOT NULL," +
                "created_at DATETIME NOT NULL, expires_at DATETIME NOT NULL, attempts INTEGER NOT NULL DEFAULT 0," +
                "used_at DATETIME, FOREIGN KEY (admin_id) REFERENCES panel_admin(id) ON DELETE CASCADE)",
            // The codes by email that confirm who you are before a dangerous operation (Access.CONFIRMED): a table
            // of their own (r21), so a login code is never valid here and the other way round.
            "CREATE TABLE IF NOT EXISTS step_up_code_email (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, admin_id INTEGER NOT NULL, code_hash TEXT NOT NULL," +
                "created_at DATETIME NOT NULL, expires_at DATETIME NOT NULL, attempts INTEGER NOT NULL DEFAULT 0," +
                "used_at DATETIME, FOREIGN KEY (admin_id) REFERENCES panel_admin(id) ON DELETE CASCADE)",
            "CREATE TABLE IF NOT EXISTS email_change_code (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, admin_id INTEGER NOT NULL, code_hash TEXT NOT NULL," +
                "target_enc TEXT NOT NULL, target_index TEXT NOT NULL," +
                "created_at DATETIME NOT NULL, expires_at DATETIME NOT NULL, attempts INTEGER NOT NULL DEFAULT 0," +
                "used_at DATETIME, FOREIGN KEY (admin_id) REFERENCES panel_admin(id) ON DELETE CASCADE)",
            // No more passwords or authenticator apps: the hashes, TOTP secrets and backup codes go.
            "UPDATE panel_admin SET password_hash = '' WHERE password_hash IS NULL OR password_hash <> ''",
            "UPDATE panel_admin SET totp_secret = NULL, totp_enabled = 0 WHERE totp_secret IS NOT NULL OR totp_enabled <> 0",
        };
        for (String s : tables) {
            try (Statement st = db().createStatement()) { st.executeUpdate(s); }
            catch (SQLException e) { LOGGER.log(Level.WARNING, "Auth schema step failed: " + s.substring(0, Math.min(60, s.length())), e); }
        }
        // In the panel's database: who did what (dates in UTC), and what is left of the passwords of before.
        String[] panel = {
            "CREATE TABLE IF NOT EXISTS audit_log (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, created_at DATETIME NOT NULL, actor TEXT NOT NULL," +
                "action TEXT NOT NULL, detail TEXT NOT NULL DEFAULT '', ip TEXT NOT NULL DEFAULT '')",
            "DROP TABLE IF EXISTS backup_codes",
            "UPDATE config SET panel_password = '' WHERE panel_password IS NULL OR panel_password <> ''",
        };
        for (String s : panel) {
            try (Statement st = panelDb().createStatement()) { st.executeUpdate(s); }
            catch (SQLException e) { LOGGER.log(Level.WARNING, "Panel schema step failed: " + s.substring(0, Math.min(60, s.length())), e); }
        }
        ensureLegacyAdmin();
        reencryptSignIn();
        assignRoles();
        assignUserHandles();
        convertOldPasskeys();
        resetLegacyCounters();
        purgeCodes(CodeFlow.values());
    }

    /**
     * The sign-in's encrypted values of before ("v1:", the data key) re-encrypted with the sign-in's key ("s1:"), at
     * every start, in the root part, which has both keys (27/11/2026): the administrators' e-mails and the address of an
     * e-mail change waiting for its code. The web part of the privilege separation has only the sign-in's key. A value
     * that does not decrypt stays as it is and is named in the log; the second start finds nothing. The blind index does
     * not change: its key is the same.
     */
    static int reencryptSignIn() {
        int n = reencrypt("panel_admin", "SELECT id, email_enc FROM panel_admin WHERE email_enc LIKE 'v1:%'",
                "UPDATE panel_admin SET email_enc = ? WHERE id = ? AND email_enc = ?");
        n += reencrypt("email_change_code", "SELECT id, target_enc FROM email_change_code WHERE target_enc LIKE 'v1:%'",
                "UPDATE email_change_code SET target_enc = ? WHERE id = ? AND target_enc = ?");
        if (n > 0) LOGGER.info("[AuthStore] DONE: " + n + " sign-in value(s) re-encrypted with the sign-in's own key");
        return n;
    }

    private static int reencrypt(String table, String select, String update) {
        List<Object[]> rows = new java.util.ArrayList<>();
        try (PreparedStatement p = db().prepareStatement(select); ResultSet r = p.executeQuery()) {
            while (r.next()) rows.add(new Object[]{r.getLong(1), r.getString(2)});
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "Sign-in values of " + table + " not read for re-encryption", e);
            return 0;
        }
        int n = 0;
        for (Object[] row : rows) {
            String old = (String) row[1];
            String plain;
            try {
                plain = DataCrypto.decrypt(old);
            } catch (RuntimeException e) {
                LOGGER.warning("[AuthStore] " + table + " " + row[0] + ": the value does not decrypt with the data key; left as it is");
                continue;
            }
            // The condition on the old value inside the UPDATE: a value changed in between is not overwritten.
            try (PreparedStatement u = db().prepareStatement(update)) {
                u.setString(1, DataCrypto.encryptSignIn(plain));
                u.setLong(2, (Long) row[0]);
                u.setString(3, old);
                n += u.executeUpdate();
            } catch (SQLException e) {
                LOGGER.log(Level.WARNING, "Sign-in value " + table + " " + row[0] + " not re-encrypted", e);
            }
        }
        return n;
    }

    /**
     * The roles on earlier installations. Until now every administrator could do everything: whoever
     * does not have a role yet becomes superadmin, and nobody loses what they could do. Then, if there is
     * no superadmin (nobody could manage the others), the oldest one becomes it.
     */
    private static void assignRoles() {
        try (Statement st = db().createStatement()) {
            int n = st.executeUpdate("UPDATE panel_admin SET role = 'superadmin' WHERE role IS NULL OR role = ''");
            if (n > 0) LOGGER.info("Role superadmin given to " + n + " administrator(s) created before roles existed");
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "Roles not assigned", e);
        }
        if (activeSuperadmins() > 0) return;
        try (Statement st = db().createStatement()) {
            int n = st.executeUpdate("UPDATE panel_admin SET role = 'superadmin' WHERE id = (SELECT MIN(id) FROM panel_admin)");
            if (n > 0) LOGGER.info("No superadmin: the oldest administrator is now superadmin");
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "Superadmin not ensured", e);
        }
    }

    /**
     * The counter of the passkeys registered by the old page did not come from the authenticator: the
     * old login increased it by one on its own at every sign-in. Apple and Google passkeys always send
     * 0, and the new check (a counter that does not go back) rejected them. An invented counter
     * detects no copy, so it restarts from 0: from the first sign-in the real one counts. Signature,
     * challenge, origin, rpId and user verification remain mandatory. The passkeys of the old page
     * are the ones without rp_id (the new ones always save it); afterwards, rp_id = '' (rpId not
     * recorded), so the step runs only once.
     */
    private static void resetLegacyCounters() {
        try (Statement st = db().createStatement()) {
            int n = st.executeUpdate("UPDATE passkeys SET sign_count = 0, rp_id = '' WHERE rp_id IS NULL AND user_handle IS NOT NULL");
            if (n > 0) LOGGER.info("Signature counter reset for " + n + " passkey(s) registered by the old login page");
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "Legacy passkey counters not reset", e);
        }
    }

    /** The user of the old config table, if it is not an administrator yet. */
    private static void ensureLegacyAdmin() {
        try (PreparedStatement p = panelDb().prepareStatement("SELECT panel_username FROM config ORDER BY id LIMIT 1");
             ResultSet r = p.executeQuery()) {
            if (!r.next()) return;
            String username = r.getString(1);
            if (username == null || username.isBlank() || adminByUsername(username).isPresent()) return;
            createAdmin(username.trim());
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "Legacy admin check failed", e);
        }
    }

    /**
     * Every administrator has an identifier for passkeys (user handle). The ones that were already
     * there get the one the old registration used (the id as text), so the passkeys already
     * created keep working.
     */
    private static void assignUserHandles() {
        try (PreparedStatement p = db().prepareStatement("SELECT id FROM panel_admin WHERE user_handle IS NULL OR user_handle = ''");
             ResultSet r = p.executeQuery()) {
            List<Long> ids = new ArrayList<>();
            while (r.next()) ids.add(r.getLong(1));
            for (long id : ids) {
                try (PreparedStatement u = db().prepareStatement("UPDATE panel_admin SET user_handle = ? WHERE id = ?")) {
                    u.setString(1, b64url(String.valueOf(id).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
                    u.setLong(2, id);
                    u.executeUpdate();
                }
            }
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "User handle assignment failed", e);
        }
    }

    /**
     * The passkeys registered by the old page had the whole attestation object, in base64, in the
     * public key field: the real COSE key is extracted from it. Those from which no key with the
     * same identifier can be extracted cannot be verified and are removed.
     */
    private static void convertOldPasskeys() {
        List<Object[]> old = new ArrayList<>();
        try (PreparedStatement p = db().prepareStatement(
                "SELECT p.id, p.credential_id, p.public_key_cose, a.user_handle FROM passkeys p JOIN panel_admin a ON a.id = p.admin_id WHERE p.user_handle IS NULL");
             ResultSet r = p.executeQuery()) {
            while (r.next()) old.add(new Object[]{r.getLong(1), r.getString(2), r.getString(3), r.getString(4)});
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "Old passkeys unreadable", e);
            return;
        }
        for (Object[] row : old) {
            long id = (Long) row[0];
            String cose = null;
            try {
                AttestationObject ao = new AttestationObject(new ByteArray(Base64.getDecoder().decode((String) row[2])));
                Optional<AttestedCredentialData> acd = ao.getAuthenticatorData().getAttestedCredentialData();
                if (acd.isPresent() && acd.get().getCredentialId().getBase64Url().equals(normalizeB64url((String) row[1])))
                    cose = acd.get().getCredentialPublicKey().getBase64Url();
            } catch (Exception ignored) {
                // It is not a readable attestation object: the passkey cannot be verified.
            }
            try (PreparedStatement u = cose != null
                    ? db().prepareStatement("UPDATE passkeys SET public_key_cose = ?, credential_id = ?, user_handle = ? WHERE id = ?")
                    : db().prepareStatement("DELETE FROM passkeys WHERE id = ?")) {
                if (cose != null) {
                    u.setString(1, cose);
                    u.setString(2, normalizeB64url((String) row[1]));
                    u.setString(3, (String) row[3]);
                    u.setLong(4, id);
                } else {
                    u.setLong(1, id);
                }
                u.executeUpdate();
            } catch (SQLException e) {
                LOGGER.log(Level.WARNING, "Old passkey " + id + " not converted", e);
            }
            if (cose == null) LOGGER.warning("Passkey " + id + " removed: no verifiable public key in the old record");
        }
    }

    // ===================== Administrators =====================

    public record Admin(long id, String username, String emailEnc, String userHandle, String role,
                        String createdAt, String lastLogin) {
        /** The email in clear text, or "" if it is not set. */
        public String email() { return emailEnc == null || emailEnc.isEmpty() ? "" : DataCrypto.decryptSignIn(emailEnc); }
        public boolean hasEmail() { return emailEnc != null && !emailEnc.isEmpty(); }
        public ByteArray userHandleBytes() {
            try { return ByteArray.fromBase64Url(userHandle); } catch (Exception e) { throw new IllegalStateException(e); }
        }
    }

    private static final String ADMIN_COLUMNS =
            "SELECT id, username, email_enc, user_handle, role, created_at, last_login FROM panel_admin ";

    private static Admin admin(ResultSet r) throws SQLException {
        return new Admin(r.getLong(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5), r.getString(6), r.getString(7));
    }

    private static Optional<Admin> oneAdmin(PreparedStatement p) throws SQLException {
        try (ResultSet r = p.executeQuery()) {
            return r.next() ? Optional.of(admin(r)) : Optional.empty();
        }
    }

    public static List<Admin> admins() {
        List<Admin> out = adminsRead();
        return out == null ? new ArrayList<>() : out;
    }

    /**
     * The same, or null when the table could not be read (MAIL-PARITY.md stage 6, from DaemoxCP Mail's pull request
     * 354): until 18/12/2026 the administrators' page drew an unreadable table as an empty list.
     */
    public static List<Admin> adminsRead() {
        List<Admin> out = new ArrayList<>();
        try (PreparedStatement p = db().prepareStatement(ADMIN_COLUMNS + "ORDER BY id");
             ResultSet r = p.executeQuery()) {
            while (r.next()) out.add(admin(r));
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "Admins unreadable", e);
            return null;
        }
        return out;
    }

    public static Optional<Admin> adminById(long id) {
        try (PreparedStatement p = db().prepareStatement(ADMIN_COLUMNS + "WHERE id = ?")) {
            p.setLong(1, id);
            return oneAdmin(p);
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "Admin unreadable", e);
            return Optional.empty();
        }
    }

    public static Optional<Admin> adminByUsername(String username) {
        if (username == null) return Optional.empty();
        try (PreparedStatement p = db().prepareStatement(ADMIN_COLUMNS + "WHERE username = ?")) {
            p.setString(1, username);
            return oneAdmin(p);
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "Admin unreadable", e);
            return Optional.empty();
        }
    }

    public static Optional<Admin> adminByEmail(String email) {
        if (email == null || email.isBlank()) return Optional.empty();
        try (PreparedStatement p = db().prepareStatement(ADMIN_COLUMNS + "WHERE email_index = ?")) {
            p.setString(1, DataCrypto.emailIndex(email));
            return oneAdmin(p);
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "Admin unreadable", e);
            return Optional.empty();
        }
    }

    public static Optional<Admin> adminByUserHandle(ByteArray handle) {
        if (handle == null) return Optional.empty();
        try (PreparedStatement p = db().prepareStatement(ADMIN_COLUMNS + "WHERE user_handle = ?")) {
            p.setString(1, handle.getBase64Url());
            return oneAdmin(p);
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "Admin unreadable", e);
            return Optional.empty();
        }
    }

    /**
     * The administrator created from the server menu: superadmin, as everyone was before roles.
     * The menu sets the email, afterwards.
     */
    public static long createAdmin(String username) {
        Created c = createAdmin(username, null, "superadmin");
        return c.result() == CreateResult.CREATED ? c.id() : -1;
    }

    public enum CreateResult { CREATED, NAME_TAKEN, EMAIL_TAKEN, FAILED }

    public record Created(CreateResult result, long id) {}

    /**
     * A new administrator, without a password: they sign in with a code sent to their email and then
     * register a passkey. Unique name and email are guaranteed by the UNIQUE constraints (no SELECT
     * before the INSERT): the error tells which of the two.
     */
    public static Created createAdmin(String username, String email, String role) {
        if (!ROLES.contains(role)) return new Created(CreateResult.FAILED, -1);
        byte[] handle = new byte[16];
        RANDOM.nextBytes(handle);
        boolean withEmail = email != null && !email.isBlank();
        try (PreparedStatement p = db().prepareStatement(
                "INSERT INTO panel_admin (username, password_hash, user_handle, role, email_enc, email_index, created_at, updated_at) VALUES (?, '', ?, ?, ?, ?, ?, ?)",
                Statement.RETURN_GENERATED_KEYS)) {
            String now = utc(Instant.now());
            p.setString(1, username);
            p.setString(2, b64url(handle));
            p.setString(3, role);
            p.setString(4, withEmail ? DataCrypto.encryptSignIn(email) : null);
            p.setString(5, withEmail ? DataCrypto.emailIndex(email) : null);
            p.setString(6, now);
            p.setString(7, now);
            p.executeUpdate();
            try (ResultSet k = p.getGeneratedKeys()) {
                return k.next() ? new Created(CreateResult.CREATED, k.getLong(1)) : new Created(CreateResult.FAILED, -1);
            }
        } catch (SQLException e) {
            String m = String.valueOf(e.getMessage());
            if (m.contains("UNIQUE") && m.contains("username")) return new Created(CreateResult.NAME_TAKEN, -1);
            if (m.contains("UNIQUE") && m.contains("email_index")) return new Created(CreateResult.EMAIL_TAKEN, -1);
            LOGGER.log(Level.WARNING, "Admin not created", e);
            return new Created(CreateResult.FAILED, -1);
        }
    }

    /** What a change of an administrator, or their removal, came to. */
    public enum Change { DONE, NOT_FOUND, LAST_SUPERADMIN, EMAIL_TAKEN, FAILED }

    /**
     * The condition that keeps the last superadmin (rule r22), inside the statement that would demote or remove the row
     * (rule r16): the row is not a superadmin's, or another superadmin stays. Until 06/12/2026 only the handler counted
     * the superadmins before writing, a count that two requests at once could both pass. Its one parameter: the row's id.
     */
    private static final String ANOTHER_SUPERADMIN_STAYS =
            "(role <> 'superadmin' OR EXISTS (SELECT 1 FROM panel_admin AS other WHERE other.role = 'superadmin' AND other.id <> ?))";

    /** Changes the role; the last superadmin is never demoted. */
    public static Change setRole(long adminId, String role) {
        if (!ROLES.contains(role)) return Change.FAILED;
        try {
            return setRole(db(), adminId, role);
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "Role not saved for admin " + adminId, e);
            return Change.FAILED;
        }
    }

    private static Change setRole(Connection c, long adminId, String role) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("UPDATE panel_admin SET role = ?, updated_at = ? WHERE id = ? AND (? = 'superadmin' OR "
                + ANOTHER_SUPERADMIN_STAYS + ")")) {
            p.setString(1, role);
            p.setString(2, utc(Instant.now()));
            p.setLong(3, adminId);
            p.setString(4, role);
            p.setLong(5, adminId);
            if (p.executeUpdate() == 1) return Change.DONE;
        }
        return there(c, adminId) ? Change.LAST_SUPERADMIN : Change.NOT_FOUND;
    }

    private static boolean there(Connection c, long adminId) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("SELECT 1 FROM panel_admin WHERE id = ?")) {
            p.setLong(1, adminId);
            try (ResultSet r = p.executeQuery()) {
                return r.next();
            }
        }
    }

    /**
     * An administrator's role and address changed together, in one transaction: both or neither (rule r16), never a new
     * address saved under a role refused. An empty address leaves it as it is. The last superadmin is never demoted.
     */
    public static Change updateAdmin(long adminId, String role, String email) {
        if (!ROLES.contains(role)) return Change.FAILED;
        Connection c = db();
        synchronized (c) {
            boolean auto = true;
            try {
                auto = c.getAutoCommit();
                c.setAutoCommit(false);
                Change done = setRole(c, adminId, role);
                if (done == Change.DONE && !email.isEmpty()) {
                    CreateResult r = changeEmail(c, adminId, email);
                    done = r == CreateResult.CREATED ? Change.DONE : r == CreateResult.EMAIL_TAKEN ? Change.EMAIL_TAKEN : Change.FAILED;
                }
                if (done == Change.DONE) c.commit();
                else c.rollback();
                return done;
            } catch (SQLException e) {
                LOGGER.log(Level.WARNING, "Admin " + adminId + " not changed", e);
                try { c.rollback(); } catch (SQLException ignored) { /* nothing to undo */ }
                return Change.FAILED;
            } finally {
                try { c.setAutoCommit(auto); } catch (SQLException ignored) { /* the connection stays as it was */ }
            }
        }
    }

    /** How many superadmins there are: at start, none makes the oldest administrator one (migrate). */
    public static int activeSuperadmins() {
        try (PreparedStatement p = db().prepareStatement("SELECT COUNT(*) FROM panel_admin WHERE role = 'superadmin'");
             ResultSet r = p.executeQuery()) {
            return r.next() ? r.getInt(1) : 0;
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "Superadmins not counted", e);
            return 0;
        }
    }

    /**
     * Removes an administrator with their passkeys and their codes, in one transaction. SQLite
     * foreign keys apply only with PRAGMA foreign_keys, so the linked rows are removed here, one
     * table at a time. The open sessions are closed by the caller (WebSessions). The last superadmin
     * is never removed: the condition is in the DELETE itself.
     */
    public static Change deleteAdmin(long adminId) {
        String[] steps = {
            "DELETE FROM passkeys WHERE admin_id = ?",
            "DELETE FROM login_code_email WHERE admin_id = ?",
            "DELETE FROM login_code_console WHERE admin_id = ?",
            "DELETE FROM email_change_code WHERE admin_id = ?",
            "DELETE FROM step_up_code_email WHERE admin_id = ?",
            "DELETE FROM panel_admin WHERE id = ? AND " + ANOTHER_SUPERADMIN_STAYS,
        };
        Connection c = db();
        synchronized (c) {
            boolean auto = true;
            try {
                auto = c.getAutoCommit();
                c.setAutoCommit(false);
                int deleted = 0;
                for (String s : steps) {
                    try (PreparedStatement p = c.prepareStatement(s)) {
                        p.setLong(1, adminId);
                        if (s.startsWith("DELETE FROM panel_admin")) p.setLong(2, adminId);
                        deleted = p.executeUpdate();
                    }
                }
                if (deleted != 1) {
                    Change why = there(c, adminId) ? Change.LAST_SUPERADMIN : Change.NOT_FOUND;
                    c.rollback();
                    return why;
                }
                c.commit();
                return Change.DONE;
            } catch (SQLException e) {
                LOGGER.log(Level.WARNING, "Admin " + adminId + " not deleted", e);
                try { c.rollback(); } catch (SQLException ignored) { /* nothing to undo */ }
                return Change.FAILED;
            } finally {
                try { c.setAutoCommit(auto); } catch (SQLException ignored) { /* the connection stays as it was */ }
            }
        }
    }

    /**
     * One row of the log, written in the panel's database: who (name), what (code in English), the details (in English)
     * and from where. Since stage 6 only the root part writes it (it signs in and manages the administrators).
     */
    public static boolean audit(String actor, String action, String detail, String ip) {
        // In the work part the line is written by the root part (WorkOps "audit"), with the request's administrator and
        // address, whatever this process says (ROOT-REDUCTION.md stage 2): its database is root's.
        if (org.daemoxcp.web.util.Shell.inWorkPart()) {
            try {
                return org.daemoxcp.web.system.WorkOps.call("audit", new org.json.JSONObject().put("action", action)
                        .put("detail", detail == null ? "" : detail)).optBoolean("written");
            } catch (java.io.IOException e) {
                java.util.logging.Logger.getLogger(AuthStore.class.getName()).warning("Audit line " + action + " not written: " + e.getMessage());
                return false;
            }
        }
        try (PreparedStatement p = panelDb().prepareStatement(
                "INSERT INTO audit_log (created_at, actor, action, detail, ip) VALUES (?, ?, ?, ?, ?)")) {
            p.setString(1, utc(Instant.now()));
            p.setString(2, actor == null ? "" : actor);
            p.setString(3, action);
            p.setString(4, detail == null ? "" : detail);
            p.setString(5, ip == null ? "" : ip);
            p.executeUpdate();
            return true;
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "Audit entry not saved: " + action, e);
            return false;
        }
    }

    // ===================== The administrator's theme and language (auth.db) =====================

    /** The administrator's theme (auto, light, dark): "auto" if they never chose one. */
    public static String adminTheme(String username) {
        try (PreparedStatement p = db().prepareStatement("SELECT theme FROM panel_admin WHERE username = ?")) {
            p.setString(1, username);
            try (ResultSet r = p.executeQuery()) {
                if (r.next() && r.getString(1) != null) return r.getString(1);
            }
        } catch (SQLException e) {
            LOGGER.log(Level.FINE, "admin theme", e);
        }
        return "auto";
    }

    /**
     * Saves the theme: only auto, light or dark. Another value is refused (false), never saved as another: until
     * 06/12/2026 it became "auto" and the answer said saved.
     */
    public static boolean setAdminTheme(String username, String theme) {
        if (!"auto".equals(theme) && !"light".equals(theme) && !"dark".equals(theme)) return false;
        try (PreparedStatement p = db().prepareStatement("UPDATE panel_admin SET theme = ?, updated_at = CURRENT_TIMESTAMP WHERE username = ?")) {
            p.setString(1, theme);
            p.setString(2, username);
            return p.executeUpdate() > 0;
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "admin theme not saved", e);
            return false;
        }
    }

    /** The language saved by the administrator (one of the panel's), or null if they never chose one. */
    public static String adminLanguage(String username) {
        try (PreparedStatement p = db().prepareStatement("SELECT language FROM panel_admin WHERE username = ?")) {
            p.setString(1, username);
            try (ResultSet r = p.executeQuery()) {
                if (r.next()) {
                    String l = r.getString(1);
                    return l != null && org.daemoxcp.web.i18n.I18n.LANGUAGES.contains(l) ? l : null;
                }
            }
        } catch (SQLException e) {
            LOGGER.log(Level.FINE, "admin language", e);
        }
        return null;
    }

    /** Saves the chosen language: only one of the panel's languages. */
    public static boolean setAdminLanguage(String username, String language) {
        if (language == null || !org.daemoxcp.web.i18n.I18n.LANGUAGES.contains(language)) return false;
        try (PreparedStatement p = db().prepareStatement("UPDATE panel_admin SET language = ?, updated_at = CURRENT_TIMESTAMP WHERE username = ?")) {
            p.setString(1, language);
            p.setString(2, username);
            return p.executeUpdate() > 0;
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "admin language not saved", e);
            return false;
        }
    }

    /** The last successful login, in UTC. */
    public static void loginRecorded(long adminId) {
        try (PreparedStatement p = db().prepareStatement("UPDATE panel_admin SET last_login = ? WHERE id = ?")) {
            p.setString(1, utc(Instant.now()));
            p.setLong(2, adminId);
            p.executeUpdate();
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "Last login not recorded for admin " + adminId, e);
        }
    }

    /** Changes the administrator's name (from the server menu). False if the name already belongs to another. */
    public static boolean renameAdmin(long adminId, String username) {
        try (PreparedStatement p = db().prepareStatement("UPDATE panel_admin SET username = ?, updated_at = ? WHERE id = ?")) {
            p.setString(1, username);
            p.setString(2, utc(Instant.now()));
            p.setLong(3, adminId);
            return p.executeUpdate() == 1;
        } catch (SQLException e) {
            LOGGER.log(Level.INFO, "Admin " + adminId + " not renamed: " + e.getMessage());
            return false;
        }
    }

    /** Sets the email (encrypted, with the blind index). False if it already belongs to another administrator. */
    public static boolean setEmail(long adminId, String email) {
        return changeEmail(adminId, email) == CreateResult.CREATED;
    }

    /** Like setEmail, but says why it failed: someone else's address (UNIQUE constraint) or a fault. */
    public static CreateResult changeEmail(long adminId, String email) {
        return changeEmail(db(), adminId, email);
    }

    /** The address as it was checked: nothing trimmed (rule r4); the blind index normalizes its own copy (rule r2). */
    private static CreateResult changeEmail(Connection c, long adminId, String email) {
        try (PreparedStatement p = c.prepareStatement(
                "UPDATE panel_admin SET email_enc = ?, email_index = ?, updated_at = ? WHERE id = ?")) {
            p.setString(1, DataCrypto.encryptSignIn(email));
            p.setString(2, DataCrypto.emailIndex(email));
            p.setString(3, utc(Instant.now()));
            p.setLong(4, adminId);
            return p.executeUpdate() == 1 ? CreateResult.CREATED : CreateResult.FAILED;
        } catch (SQLException e) {
            // The UNIQUE constraint on the index: the address already belongs to another administrator.
            LOGGER.log(Level.INFO, "Email not saved for admin " + adminId + ": " + e.getMessage());
            return String.valueOf(e.getMessage()).contains("UNIQUE") ? CreateResult.EMAIL_TAKEN : CreateResult.FAILED;
        }
    }

    // ===================== Passkey =====================

    /** rpId: the panel's address the passkey was made for; "" for the passkeys of the panel of before (not recorded). */
    public record Passkey(long id, long adminId, String credentialId, String publicKeyCose, long signCount,
                          String name, String createdAt, String lastUsedAt, String userHandle, String rpId) {}

    private static final String PASSKEY_COLUMNS =
            "SELECT id, admin_id, credential_id, public_key_cose, sign_count, name, created_at, last_used_at, user_handle, rp_id "
            + "FROM passkeys ";

    private static List<Passkey> passkeys(PreparedStatement p) throws SQLException {
        List<Passkey> out = new ArrayList<>();
        try (ResultSet r = p.executeQuery()) {
            while (r.next()) out.add(new Passkey(r.getLong(1), r.getLong(2), r.getString(3), r.getString(4), r.getLong(5),
                    r.getString(6), r.getString(7), r.getString(8), r.getString(9),
                    r.getString(10) == null ? "" : r.getString(10)));
        }
        return out;
    }

    public static List<Passkey> passkeysOf(long adminId) {
        List<Passkey> out = passkeysRead(adminId);
        return out == null ? List.of() : out;
    }

    /**
     * The same, or null when they could not be read: what shows them (the account page, the administrators' count)
     * says so instead of "no passkey" (MAIL-PARITY.md stage 6). The checks keep passkeysOf: none is the careful reading
     * there (the last passkey is not removed, a confirmation by passkey is not offered).
     */
    public static List<Passkey> passkeysRead(long adminId) {
        try (PreparedStatement p = db().prepareStatement(PASSKEY_COLUMNS + "WHERE admin_id = ? AND user_handle IS NOT NULL ORDER BY id")) {
            p.setLong(1, adminId);
            return passkeys(p);
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "Passkeys unreadable", e);
            return null;
        }
    }

    /**
     * The names the passkeys in use were made for (their rpId), lowercase: only a signed-in administrator registers one, so
     * each is a name an administrator has used. The panel answers to them too (HostCheck). Empty if they cannot be read.
     */
    public static List<String> passkeyNames() {
        List<String> out = new ArrayList<>();
        try (PreparedStatement p = db().prepareStatement(
                "SELECT DISTINCT lower(rp_id) FROM passkeys WHERE user_handle IS NOT NULL AND rp_id IS NOT NULL AND rp_id <> ''");
             ResultSet r = p.executeQuery()) {
            while (r.next()) out.add(r.getString(1));
        } catch (Exception e) {
            // No sign-in database yet, or not readable now: the configured name alone.
            LOGGER.log(Level.FINE, "The passkeys' names unreadable", e);
        }
        return out;
    }

    public static List<Passkey> passkeysByCredentialId(String credentialIdB64url) {
        try (PreparedStatement p = db().prepareStatement(PASSKEY_COLUMNS + "WHERE credential_id = ? AND user_handle IS NOT NULL")) {
            p.setString(1, credentialIdB64url);
            return passkeys(p);
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "Passkey unreadable", e);
            return List.of();
        }
    }

    public static boolean addPasskey(long adminId, String credentialId, String publicKeyCose, long signCount,
                                     String name, String rpId, String userHandle) {
        try (PreparedStatement p = db().prepareStatement(
                "INSERT INTO passkeys (admin_id, credential_id, public_key_cose, sign_count, name, created_at, rp_id, user_handle) VALUES (?, ?, ?, ?, ?, ?, ?, ?)")) {
            p.setLong(1, adminId);
            p.setString(2, credentialId);
            p.setString(3, publicKeyCose);
            p.setLong(4, signCount);
            p.setString(5, name);
            p.setString(6, utc(Instant.now()));
            p.setString(7, rpId);
            p.setString(8, userHandle);
            return p.executeUpdate() == 1;
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "Passkey not saved", e);
            return false;
        }
    }

    public static void passkeyUsed(String credentialId, long signCount) {
        try (PreparedStatement p = db().prepareStatement(
                "UPDATE passkeys SET sign_count = ?, last_used_at = ? WHERE credential_id = ?")) {
            p.setLong(1, signCount);
            p.setString(2, utc(Instant.now()));
            p.setString(3, credentialId);
            p.executeUpdate();
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "Passkey use not recorded", e);
        }
    }

    public static boolean deletePasskey(long id, long adminId) {
        try (PreparedStatement p = db().prepareStatement("DELETE FROM passkeys WHERE id = ? AND admin_id = ?")) {
            p.setLong(1, id);
            p.setLong(2, adminId);
            return p.executeUpdate() == 1;
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "Passkey not deleted", e);
            return false;
        }
    }

    // ===================== One-time codes, one table per flow =====================

    /** The three flows, each with its own constant statements. */
    public enum CodeFlow {
        EMAIL_LOGIN(
            "UPDATE login_code_email SET used_at = ? WHERE admin_id = ? AND used_at IS NULL",
            "INSERT INTO login_code_email (admin_id, code_hash, created_at, expires_at) VALUES (?, ?, ?, ?)",
            "SELECT id, admin_id, code_hash, attempts, NULL, NULL FROM login_code_email WHERE admin_id = ? AND used_at IS NULL AND expires_at > ? ORDER BY id DESC",
            "SELECT id, admin_id, code_hash, attempts, NULL, NULL FROM login_code_email WHERE used_at IS NULL AND expires_at > ? ORDER BY id DESC",
            "UPDATE login_code_email SET attempts = attempts + 1 WHERE id = ?",
            "UPDATE login_code_email SET used_at = ? WHERE id = ? AND used_at IS NULL",
            "DELETE FROM login_code_email WHERE expires_at < ?"),
        CONSOLE_LOGIN(
            "UPDATE login_code_console SET used_at = ? WHERE admin_id = ? AND used_at IS NULL",
            "INSERT INTO login_code_console (admin_id, code_hash, created_at, expires_at) VALUES (?, ?, ?, ?)",
            "SELECT id, admin_id, code_hash, attempts, NULL, NULL FROM login_code_console WHERE admin_id = ? AND used_at IS NULL AND expires_at > ? ORDER BY id DESC",
            "SELECT id, admin_id, code_hash, attempts, NULL, NULL FROM login_code_console WHERE used_at IS NULL AND expires_at > ? ORDER BY id DESC",
            "UPDATE login_code_console SET attempts = attempts + 1 WHERE id = ?",
            "UPDATE login_code_console SET used_at = ? WHERE id = ? AND used_at IS NULL",
            "DELETE FROM login_code_console WHERE expires_at < ?"),
        STEP_UP_EMAIL(
            "UPDATE step_up_code_email SET used_at = ? WHERE admin_id = ? AND used_at IS NULL",
            "INSERT INTO step_up_code_email (admin_id, code_hash, created_at, expires_at) VALUES (?, ?, ?, ?)",
            "SELECT id, admin_id, code_hash, attempts, NULL, NULL FROM step_up_code_email WHERE admin_id = ? AND used_at IS NULL AND expires_at > ? ORDER BY id DESC",
            "SELECT id, admin_id, code_hash, attempts, NULL, NULL FROM step_up_code_email WHERE used_at IS NULL AND expires_at > ? ORDER BY id DESC",
            "UPDATE step_up_code_email SET attempts = attempts + 1 WHERE id = ?",
            "UPDATE step_up_code_email SET used_at = ? WHERE id = ? AND used_at IS NULL",
            "DELETE FROM step_up_code_email WHERE expires_at < ?"),
        EMAIL_CHANGE(
            "UPDATE email_change_code SET used_at = ? WHERE admin_id = ? AND used_at IS NULL",
            "INSERT INTO email_change_code (admin_id, code_hash, created_at, expires_at, target_enc, target_index) VALUES (?, ?, ?, ?, ?, ?)",
            "SELECT id, admin_id, code_hash, attempts, target_enc, target_index FROM email_change_code WHERE admin_id = ? AND used_at IS NULL AND expires_at > ? ORDER BY id DESC",
            "SELECT id, admin_id, code_hash, attempts, target_enc, target_index FROM email_change_code WHERE used_at IS NULL AND expires_at > ? ORDER BY id DESC",
            "UPDATE email_change_code SET attempts = attempts + 1 WHERE id = ?",
            "UPDATE email_change_code SET used_at = ? WHERE id = ? AND used_at IS NULL",
            "DELETE FROM email_change_code WHERE expires_at < ?");

        final String invalidate, insert, activeOf, activeAll, attempt, consume, purge;

        CodeFlow(String invalidate, String insert, String activeOf, String activeAll, String attempt, String consume, String purge) {
            this.invalidate = invalidate; this.insert = insert; this.activeOf = activeOf; this.activeAll = activeAll;
            this.attempt = attempt; this.consume = consume; this.purge = purge;
        }
    }

    public record CodeRow(long id, long adminId, String codeHash, int attempts, String targetEnc, String targetIndex) {}

    /** Saves a new code and cancels the still valid ones of the same administrator; the ones expired for more than a day go. */
    public static boolean saveCode(CodeFlow flow, long adminId, String codeHash, Instant expires, String targetEnc, String targetIndex) {
        String now = utc(Instant.now());
        try (PreparedStatement inv = db().prepareStatement(flow.invalidate);
             PreparedStatement ins = db().prepareStatement(flow.insert)) {
            inv.setString(1, now);
            inv.setLong(2, adminId);
            inv.executeUpdate();
            ins.setLong(1, adminId);
            ins.setString(2, codeHash);
            ins.setString(3, now);
            ins.setString(4, utc(expires));
            if (flow == CodeFlow.EMAIL_CHANGE) {
                ins.setString(5, targetEnc);
                ins.setString(6, targetIndex);
            }
            boolean saved = ins.executeUpdate() == 1;
            purgeCodes(flow);
            return saved;
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "Code not saved (" + flow + ")", e);
            return false;
        }
    }

    private static List<CodeRow> codes(PreparedStatement p) throws SQLException {
        List<CodeRow> out = new ArrayList<>();
        try (ResultSet r = p.executeQuery()) {
            while (r.next()) out.add(new CodeRow(r.getLong(1), r.getLong(2), r.getString(3), r.getInt(4), r.getString(5), r.getString(6)));
        }
        return out;
    }

    /** The still valid codes of one administrator (adminId >= 0) or of all (adminId < 0). */
    public static List<CodeRow> activeCodes(CodeFlow flow, long adminId) {
        String now = utc(Instant.now());
        try (PreparedStatement p = db().prepareStatement(adminId >= 0 ? flow.activeOf : flow.activeAll)) {
            if (adminId >= 0) { p.setLong(1, adminId); p.setString(2, now); }
            else p.setString(1, now);
            return codes(p);
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "Codes unreadable (" + flow + ")", e);
            return List.of();
        }
    }

    public static void codeAttempt(CodeFlow flow, long id) {
        try (PreparedStatement p = db().prepareStatement(flow.attempt)) {
            p.setLong(1, id);
            p.executeUpdate();
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "Code attempt not recorded (" + flow + ")", e);
        }
    }

    /** Uses the code: true only for the first request that succeeds (one row updated). */
    public static boolean consumeCode(CodeFlow flow, long id) {
        try (PreparedStatement p = db().prepareStatement(flow.consume)) {
            p.setString(1, utc(Instant.now()));
            p.setLong(2, id);
            return p.executeUpdate() == 1;
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "Code not consumed (" + flow + ")", e);
            return false;
        }
    }

    /**
     * Removes the codes that expired more than a day ago: at every start, and at every new one of the same kind. Until
     * 1.0.6 nothing called this, and the rows (a code's keyed hash, whose it was, when) stayed for ever.
     */
    private static void purgeCodes(CodeFlow... flows) {
        String limit = utc(Instant.now().minusSeconds(86400));
        for (CodeFlow f : flows) {
            try (PreparedStatement p = db().prepareStatement(f.purge)) {
                p.setString(1, limit);
                p.executeUpdate();
            } catch (SQLException e) {
                LOGGER.log(Level.WARNING, "Old codes not purged (" + f + ")", e);
            }
        }
    }

    // ===================== Helpers =====================

    static String b64url(byte[] b) { return Base64.getUrlEncoder().withoutPadding().encodeToString(b); }

    /** An identifier in base64 (standard or url, with or without "=") in the base64url form without "=". */
    static String normalizeB64url(String s) {
        if (s == null) return null;
        return s.trim().replace('+', '-').replace('/', '_').replace("=", "");
    }
}
