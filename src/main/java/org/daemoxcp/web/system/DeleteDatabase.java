package org.daemoxcp.web.system;

import org.json.JSONArray;
import org.json.JSONObject;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.i18n.I18n;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * Deleting a database and its MySQL user, with a confirmation that cannot be given by mistake.
 *
 * Before, one click on "Delete" in a window that only asked "Delete X and user
 * Y?" was enough. Now, and the server checks it, not the page:
 *  1. the preview says what is lost (tables, size) and hands out a one-time token, tied
 *     to the session, the database and the user, that expires after five minutes;
 *  2. deleting needs that token and the database name typed exactly; if the panel
 *     account has passkeys, also the confirmation with one of them (a signature verified by the
 *     server, tied to this session: whoever steals the session does not have the passkey);
 *  3. before deleting, a copy of the database is made (it can be skipped, but it is on):
 *     if the copy fails nothing is deleted. The copy goes into sql_exports, where the
 *     SQL Export page shows it and lets you download it.
 *
 * Database and user go away together: in the panel every database has its own user and every
 * user its own database. If MySQL said otherwise (a user created by hand with privileges
 * on another database too), the preview shows it first.
 *
 * Only a pair that is in the panel's list is deleted, and never a MySQL system database or
 * user (mysql, sys, root...): before, sending those names in the request was enough.
 *
 * The copy can take minutes, and the panel server serves one request at a time: that is
 * why copy and deletion run in a separate job, and the page follows its state.
 *
 * A refusal is {"success": false, "error": text}, as on every page (PAGES-SHAPE.md), and what failed in MySQL is said by
 * its error number, never by its text (rule r19): until 06/12/2026 a refusal came as "message", and a failure of the
 * copy, of the deletion or of the list carried the exception's words, a path among them, into the page.
 */
public final class DeleteDatabase {

    private static final Logger LOGGER = Logger.getLogger(DeleteDatabase.class.getName());

    private DeleteDatabase() {}

    /** How long a confirmation is valid: the time to read the preview and type the name. */
    static final long CONFIRM_TIMEOUT_MS = TimeUnit.MINUTES.toMillis(5);
    /** Wrong attempts (name or passkey) before the token is no longer valid. */
    static final int ATTEMPTS = 3;
    /** Maximum number of open confirmations: beyond that, the oldest ones go away. */
    static final int MAX_CONFIRMATIONS = 200;
    /** For how long you can still ask how a finished job went. */
    static final long KEEP_JOBS_MS = TimeUnit.MINUTES.toMillis(30);

    /** Like the names the panel creates: letters, digits and underscore. */
    private static final Pattern NAME_PATTERN = Pattern.compile("[A-Za-z0-9_]{3,64}");
    /** The hosts of mysql.user end up between quotes in DROP USER: only these characters. */
    private static final Pattern HOST = Pattern.compile("[A-Za-z0-9.%_:-]{1,255}");
    /** MySQL's own: the panel does not delete them, not even if someone puts them in the list. */
    static final Set<String> SYSTEM_DATABASES = SiteMysqlHost.SYSTEM_DATABASES;
    static final Set<String> SYSTEM_USERS = Set.of("root", "mysql", "mariadb.sys", "mysql.sys",
            "mysql.session", "mysql.infoschema", "debian-sys-maint");

    // ===================== What lies outside: MySQL and the passkey confirmation =====================

    /** The operations on MySQL. Separate so that the tests can replace them. */
    interface Mysql {
        boolean databaseExists(String db) throws Exception;
        /** {number of tables, bytes of data and indexes}. */
        long[] tablesAndSize(String db) throws Exception;
        /** The other databases on which the user has privileges. */
        List<String> otherDatabases(String user, String db) throws Exception;
        /**
         * The account the panel made for this pair: at most one host, the one SiteMysqlHost.ofPair finds (security
         * review 01/12/2026, F43). Until then every host of the name in mysql.user, so a pair the panel had adopted
         * dropped a hand-made account of the same name at another address too. An exception when it cannot be told.
         */
        List<String> host(String user, String db) throws Exception;
        /** The copy of the database: the path of the file. An error means no copy. */
        Path copy(String db) throws Exception;
        void delete(String db, String user, List<String> host) throws Exception;
    }

    /** The confirmation with a passkey of the panel user. */
    interface PasskeyConfirmation {
        /** True if the panel user has passkeys: then the deletion asks for one. */
        boolean isNeeded(String panelUser);
        /** An exception if the assertion is not a valid signature of one of their passkeys, for this session. */
        void verify(String session, String panelUser, String request, String credential) throws Exception;
    }

    /** The list of the panel's databases (the MySQL databases page). */
    interface Inventory {
        boolean contains(String database, String user) throws Exception;
        /** Removes the row, when database and user are gone. */
        void remove(String database, String user) throws Exception;
    }

    static Mysql mysql = new RealMysql();
    static Inventory inventory = new Inventory() {
        @Override public boolean contains(String database, String user) throws Exception {
            return Main.dbManager.mysqlUserExists(user, database);
        }
        @Override public void remove(String database, String user) {
            Main.dbManager.deleteMysqlUser(user, database);
        }
    };
    static PasskeyConfirmation passkeyConfirmation = new PasskeyConfirmation() {
        @Override public boolean isNeeded(String panelUser) {
            return org.daemoxcp.web.security.AuthStore.adminByUsername(panelUser)
                    .map(a -> !org.daemoxcp.web.security.AuthStore.passkeysOf(a.id()).isEmpty()).orElse(false);
        }
        @Override public void verify(String session, String panelUser, String request, String credential) throws Exception {
            org.daemoxcp.web.security.AuthStore.Admin a = org.daemoxcp.web.security.AuthStore.adminByUsername(panelUser)
                    .orElseThrow(() -> new IllegalStateException("no admin"));
            org.daemoxcp.web.security.PasskeyService.finishStepUp(request, session, a.id(), credential);
        }
    };
    /**
     * The work part (ROOT-REDUCTION.md stage 2): the passkey confirmation is root's, with the session of the request
     * (WorkOps "passkey_needed" and "passkey_verify": the work part has no session and no sign-in database), and the
     * job keeps its request's token for the operations it uses (the copy).
     */
    public static void useWorkPart() {
        passkeyConfirmation = new PasskeyConfirmation() {
            @Override public boolean isNeeded(String panelUser) {
                try {
                    return WorkOps.call("passkey_needed", null).optBoolean("needed", true);
                } catch (java.io.IOException e) {
                    return true;   // not known: asked, and the verification then says why it cannot be done
                }
            }
            @Override public void verify(String session, String panelUser, String request, String credential) throws Exception {
                WorkOps.call("passkey_verify", new org.json.JSONObject().put("request", request).put("credential", credential));
            }
        };
        Executor plain = executor;
        executor = job -> plain.execute(WorkOps.withToken(job));
    }

    /** Where copy and deletion run. The tests run it right away, in the same thread. */
    static Executor executor = job -> {
        Thread t = new Thread(job, "delete-database");
        t.setDaemon(true);
        t.start();
    };
    /** The time, in milliseconds. The tests move it. */
    static java.util.function.LongSupplier clock = System::currentTimeMillis;

    private static final SecureRandom RANDOM = new SecureRandom();

    // ===================== Confirmations and jobs =====================

    private static final class Confirmation {
        final String session, database, user;
        final long expiry;
        final boolean needsPasskey;
        int wrongAttempts = 0;
        Confirmation(String session, String database, String user, long expiry, boolean needsPasskey) {
            this.session = session; this.database = database; this.user = user; this.expiry = expiry;
            this.needsPasskey = needsPasskey;
        }
    }

    static final class Job {
        final String id, session, database, user;
        volatile String phase = I18n.tr("server.dbDelete.phase.starting");
        volatile boolean finished = false, succeeded = false;
        volatile String message = "";
        volatile String copy = "";
        /** When it finished (clock), 0 while it runs. */
        volatile long finishedAt = 0;
        /** When it was asked for (clock). */
        final long started = clock.getAsLong();
        Job(String id, String session, String database, String user) {
            this.id = id; this.session = session; this.database = database; this.user = user;
        }
        JSONObject json() {
            return new JSONObject().put("success", true).put("job", id).put("database", database).put("user", user)
                    .put("phase", phase).put("finished", finished).put("succeeded", succeeded)
                    .put("message", message).put("copy", copy);
        }
    }

    private static final Map<String, Confirmation> confirmations = new ConcurrentHashMap<>();
    private static final Map<String, Job> jobs = new ConcurrentHashMap<>();
    // The restart of the server waits for a deletion (RunningWork): one cut off halfway leaves the copy without the drop.
    static {
        RunningWork.watch(() -> {
            long now = clock.getAsLong();
            for (Job j : jobs.values())
                if (!j.finished && now - j.started < RunningWork.STUCK_MS)
                    return RunningWork.described(I18n.tr("server.restartLock.dbDelete", Map.of("database", j.database)), j.id);
            return null;
        });
    }

    /** A response: the HTTP code and the JSON body. */
    public record Reply(int status, JSONObject body) {}

    private static Reply error(int status, String message) {
        return new Reply(status, new JSONObject().put("success", false).put("error", message));
    }

    private static String newId() {
        byte[] b = new byte[32];
        RANDOM.nextBytes(b);
        return HexFormat.of().formatHex(b);
    }

    private static void cleanUp() {
        long now = clock.getAsLong();
        confirmations.values().removeIf(c -> c.expiry <= now);
        jobs.values().removeIf(l -> l.finished && now - l.finishedAt > KEEP_JOBS_MS);
        while (confirmations.size() >= MAX_CONFIRMATIONS) {
            String oldest = null;
            long earliest = Long.MAX_VALUE;
            for (Map.Entry<String, Confirmation> e : confirmations.entrySet())
                if (e.getValue().expiry < earliest) { earliest = e.getValue().expiry; oldest = e.getKey(); }
            if (oldest == null) break;
            confirmations.remove(oldest);
        }
    }

    static String size(long totalBytes) {
        if (totalBytes < 1024) return totalBytes + " byte";
        if (totalBytes < 1024L * 1024) return String.format(java.util.Locale.ITALY, "%.1f KB", totalBytes / 1024.0);
        if (totalBytes < 1024L * 1024 * 1024) return String.format(java.util.Locale.ITALY, "%.1f MB", totalBytes / (1024.0 * 1024));
        return String.format(java.util.Locale.ITALY, "%.2f GB", totalBytes / (1024.0 * 1024 * 1024));
    }

    // ===================== Preview =====================

    /**
     * What is lost by deleting database and user, and the token to do it. Deletes nothing.
     *
     * @param panelUser        who is logged in: needed to know whether to ask for the passkey
     * @param passkeyPossible  false when the panel is reached through an IP address: passkeys need a domain name.
     *                         It never decides whether the passkey is asked (security review 01/12/2026, F23): the
     *                         Host comes with the request, and whoever holds a stolen session would send an IP to skip
     *                         it. Who has passkeys confirms with one, so by IP their deletion is refused.
     */
    public static Reply preview(String session, String panelUser, String database, String user, boolean passkeyPossible) {
        if (session == null || session.isBlank()) return error(401, I18n.tr("server.common.sessionExpired"));
        cleanUp();
        Reply no = notDeletable(database, user);
        if (no != null) return no;
        JSONObject r = new JSONObject().put("success", true).put("database", database).put("user", user);
        try {
            boolean exists = mysql.databaseExists(database);
            r.put("exists", exists);
            if (exists) {
                long[] td = mysql.tablesAndSize(database);
                r.put("tables", td[0]).put("size", size(td[1])).put("byte", td[1]);
            }
            r.put("otherDatabases", new JSONArray(mysql.otherDatabases(user, database)));
            JSONArray account = new JSONArray();
            for (String h : mysql.host(user, database)) account.put(user + "@" + h);
            r.put("account", account);
        } catch (IllegalStateException twoAccounts) {
            return error(409, I18n.tr("server.db.twoAccounts", Map.of("name", user)));
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Deletion preview of " + database + " failed", e);
            return error(502, I18n.tr("server.dbDelete.mysqlError", Map.of("error", org.daemoxcp.web.db.MysqlLocal.said(e))));
        }
        boolean needsPasskey = passkeyConfirmation.isNeeded(panelUser);
        if (needsPasskey && !passkeyPossible) return error(403, I18n.tr("server.dbDelete.passkeyByName"));
        String token = newId();
        long expiry = clock.getAsLong() + CONFIRM_TIMEOUT_MS;
        confirmations.put(token, new Confirmation(session, database, user, expiry, needsPasskey));
        return new Reply(200, r.put("token", token).put("expiresInSeconds", CONFIRM_TIMEOUT_MS / 1000)
                .put("needsPasskey", needsPasskey));
    }

    /** Why this pair cannot be deleted, or null if it can. */
    private static Reply notDeletable(String database, String user) {
        if (database == null || !NAME_PATTERN.matcher(database).matches()) return error(400, I18n.tr("server.dbDelete.badDbName"));
        if (user == null || !NAME_PATTERN.matcher(user).matches()) return error(400, I18n.tr("server.dbDelete.badUserName"));
        if (SYSTEM_DATABASES.contains(database.toLowerCase(java.util.Locale.ROOT)))
            return error(403, I18n.tr("server.dbDelete.systemDb", Map.of("name", database)));
        if (SYSTEM_USERS.contains(user.toLowerCase(java.util.Locale.ROOT)))
            return error(403, I18n.tr("server.dbDelete.systemUser", Map.of("name", user)));
        try {
            if (!inventory.contains(database, user))
                return error(404, I18n.tr("server.dbDelete.notListed", Map.of("database", database, "user", user)));
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Panel database list unreadable", e);
            return error(500, I18n.tr("server.dbDelete.listUnreadable"));
        }
        return null;
    }

    // ===================== Deletion =====================

    /**
     * Deletes database and user, if the confirmation holds. Replies right away with the job: copy and
     * deletion run separately, and status() says how far they are.
     *
     * @param typed       the database name typed by the administrator: it must be identical
     * @param request     the request for the passkey confirmation (PasskeyService.startStepUp), if needed
     * @param credential  the authenticator's response to that request, in JSON
     * @param copy        whether to copy the database first
     */
    public static synchronized Reply delete(String session, String panelUser, String database, String user,
                                   String token, String typed, String request, String credential, boolean copy) {
        if (session == null || session.isBlank()) return error(401, I18n.tr("server.common.sessionExpired"));
        cleanUp();
        Confirmation c = token == null ? null : confirmations.get(token);
        if (c == null || c.expiry <= clock.getAsLong())
            return error(410, I18n.tr("server.dbDelete.expired"));
        if (!c.session.equals(session) || !c.database.equals(database) || !c.user.equals(user))
            return error(403, I18n.tr("server.dbDelete.wrongConfirm"));

        if (typed == null || !typed.equals(database))
            return wrong(token, c, I18n.tr("server.dbDelete.wrongName", Map.of("name", database)));

        if (c.needsPasskey) {
            try {
                passkeyConfirmation.verify(session, panelUser, request, credential);
            } catch (Exception e) {
                return wrong(token, c, I18n.tr("server.dbDelete.badPasskey"));
            }
        }

        // From here on the token is no longer valid, whatever happens: one confirmation, one deletion.
        confirmations.remove(token);
        Reply no = notDeletable(database, user);
        if (no != null) return no;
        for (Job l : jobs.values())
            if (!l.finished && l.database.equals(database))
                return error(409, I18n.tr("server.dbDelete.inProgress", Map.of("name", database)));

        Job l = new Job(newId(), session, database, user);
        jobs.put(l.id, l);
        LOGGER.info("Deletion of " + database + " and user " + user + " started by " + panelUser
                + (copy ? ", with copy" : ", WITHOUT copy"));
        executor.execute(I18n.withCurrent(() -> run(l, copy, panelUser)));
        return new Reply(202, l.json());
    }

    private static Reply wrong(String token, Confirmation c, String message) {
        c.wrongAttempts++;
        if (c.wrongAttempts >= ATTEMPTS) {
            confirmations.remove(token);
            return error(403, message + " " + I18n.tr("server.dbDelete.tooManyAttempts"));
        }
        return error(400, message + " " + I18n.tr("server.dbDelete.attemptsLeft", Map.of("n", ATTEMPTS - c.wrongAttempts)));
    }

    private static void run(Job l, boolean copy, String panelUser) {
        try {
            if (copy) {
                l.phase = I18n.tr("server.dbDelete.phase.copy");
                try {
                    if (mysql.databaseExists(l.database)) l.copy = mysql.copy(l.database).toString();
                } catch (Exception e) {
                    l.message = I18n.tr("server.dbDelete.copyFailed", Map.of("error", org.daemoxcp.web.db.MysqlLocal.said(e)));
                    LOGGER.log(Level.WARNING, "Deletion of " + l.database + " stopped: copy failed", e);
                    return;
                }
            }
            l.phase = I18n.tr("server.dbDelete.phase.delete");
            mysql.delete(l.database, l.user, mysql.host(l.user, l.database));
            // Database and user are gone: the row of the list goes away with them.
            String listLeft = "";
            try {
                inventory.remove(l.database, l.user);
            } catch (Exception e) {
                listLeft = " " + I18n.tr("server.dbDelete.rowLeft", Map.of("error", e.getClass().getSimpleName()));  // the list is SQLite: its kind
                LOGGER.log(Level.WARNING, "Row of " + l.database + " left in the panel list", e);
            }
            l.succeeded = true;
            l.message = I18n.tr("server.dbDelete.done", Map.of("database", l.database, "user", l.user)) + listLeft + " "
                    + (l.copy.isEmpty() ? I18n.tr(copy ? "server.dbDelete.nothingToCopy" : "server.dbDelete.noCopy")
                                         : I18n.tr("server.dbDelete.copyIn", Map.of("file", String.valueOf(Path.of(l.copy).getFileName()))));
            LOGGER.info("Deleted " + l.database + " and user " + l.user + " (" + panelUser + ")"
                    + (l.copy.isEmpty() ? "" : ", copy in " + l.copy));
        } catch (Exception e) {
            l.message = I18n.tr("server.dbDelete.failed", Map.of("error", org.daemoxcp.web.db.MysqlLocal.said(e)))
                    + (l.copy.isEmpty() ? "" : " " + I18n.tr("server.dbDelete.copyKept", Map.of("file", String.valueOf(Path.of(l.copy).getFileName()))));
            LOGGER.log(Level.SEVERE, "Deletion of " + l.database + " failed", e);
        } finally {
            // `finished` last: whoever reads the state and sees it true already finds the message.
            l.phase = I18n.tr("server.dbDelete.phase.done");
            l.finishedAt = clock.getAsLong();
            l.finished = true;
        }
    }

    /** How far a job has got. Only the session that started it can see it. */
    public static Reply status(String session, String id) {
        cleanUp();
        Job l = id == null ? null : jobs.get(id);
        if (l == null || !l.session.equals(session)) return error(404, I18n.tr("server.dbDelete.unknownJob"));
        return new Reply(200, l.json());
    }

    // ===================== Real MySQL =====================

    /** Where the copy goes: the SQL Export directory, next to the jar. */
    static Path backupFolder() {
        try {
            Path jar = Path.of(DeleteDatabase.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            return jar.getParent().resolve("sql_exports");
        } catch (Exception e) {
            return Path.of("sql_exports");
        }
    }

    private static final class RealMysql implements Mysql {

        private static String password() throws Exception {
            // The secrets file alone (the work part has no config table: ROOT-REDUCTION.md stage 2).
            return org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword();
        }

        /**
         * One connection per operation, closed at the end. Not the panel's shared one:
         * copy and deletion run in a separate thread, while the server answers other requests.
         */
        private static Connection connection() throws Exception {
            return Main.dbManager.newMysqlRootConnection(password());
        }

        @Override public boolean databaseExists(String db) throws Exception {
            try (Connection c = connection(); PreparedStatement p = c.prepareStatement(
                    "SELECT 1 FROM information_schema.SCHEMATA WHERE SCHEMA_NAME = ?")) {
                p.setString(1, db);
                try (ResultSet r = p.executeQuery()) { return r.next(); }
            }
        }

        @Override public long[] tablesAndSize(String db) throws Exception {
            try (Connection c = connection(); PreparedStatement p = c.prepareStatement(
                    "SELECT COUNT(*), COALESCE(SUM(DATA_LENGTH + INDEX_LENGTH), 0) FROM information_schema.TABLES WHERE TABLE_SCHEMA = ?")) {
                p.setString(1, db);
                try (ResultSet r = p.executeQuery()) { return r.next() ? new long[] { r.getLong(1), r.getLong(2) } : new long[] { 0, 0 }; }
            }
        }

        @Override public List<String> otherDatabases(String user, String db) throws Exception {
            List<String> others = new ArrayList<>();
            // Privileges on a whole database (mysql.db) or on its tables (mysql.tables_priv).
            // In mysql.db the name can have escaped wildcards (\_): it is compared without them.
            try (Connection c = connection(); PreparedStatement p = c.prepareStatement(
                    "SELECT Db FROM mysql.db WHERE User = ? UNION SELECT Db FROM mysql.tables_priv WHERE User = ?")) {
                p.setString(1, user);
                p.setString(2, user);
                try (ResultSet r = p.executeQuery()) {
                    while (r.next()) {
                        String d = r.getString(1).replace("\\", "");
                        if (!d.equals(db) && !others.contains(d)) others.add(d);
                    }
                }
            }
            return others;
        }

        @Override public List<String> host(String user, String db) throws Exception {
            try (Connection c = connection()) {
                String h = SiteMysqlHost.ofPair(c, user, db);
                return h == null ? List.of() : List.of(h);
            }
        }

        @Override public Path copy(String db) throws Exception {
            // Into sql_exports, the work part's since ROOT-REDUCTION.md stage 5: mysqldump as the work part's user.
            return copyHere(db);
        }

        @Override public void delete(String db, String user, List<String> host) throws Exception {
            // DROP DATABASE and DROP USER do not accept parameters: names pass only if they are made
            // of letters, digits and underscore (checked earlier), hosts only if they have the
            // characters of a host.
            if (!NAME_PATTERN.matcher(db).matches() || !NAME_PATTERN.matcher(user).matches())
                throw new IllegalArgumentException("invalid name");
            for (String h : host)
                if (!HOST.matcher(h).matches()) throw new IllegalArgumentException("invalid MySQL host: " + h);
            try (Connection c = connection(); Statement s = c.createStatement()) {
                s.execute("DROP DATABASE IF EXISTS `" + db + "`");
                for (String h : host) s.execute("DROP USER IF EXISTS '" + user + "'@'" + h + "'");
                s.execute("FLUSH PRIVILEGES");
            }
            // Its own certificate revoked and removed (MysqlAccounts): no key of an account that is gone stays valid.
            MysqlAccounts.forget(user);
        }
    }

    /** The copy into sql_exports, by this process (the work part's; MysqlBackup). */
    static Path copyHere(String db) throws Exception {
        Path folder = SiteFiles.privateFolder(backupFolder());
        String when = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")
                .format(Instant.ofEpochMilli(clock.getAsLong()).atOffset(ZoneOffset.UTC));
        // The same format as the SQL Export page, which shows it and lets you download
        // it; it can be reimported with SQL Import into a recreated database.
        Path file = folder.resolve(db + "-before-deletion-" + when + ".sql");
        try {
            MysqlBackup.export(db, org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword(), file, null, null);
        } catch (Exception e) {
            // A half-done copy would look good: remove it.
            Files.deleteIfExists(file);
            throw e;
        }
        return file;
    }
}
