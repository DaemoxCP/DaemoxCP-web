package org.daemoxcp.web.system;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.logging.Logger;

/**
 * A MySQL user of its own for each Debezium connector on this machine's MySQL (26/11/2026).
 *
 * <p>Change data capture needs {@code REPLICATION SLAVE} and {@code REPLICATION CLIENT} (and {@code RELOAD} for the
 * snapshot) on every database: whoever has them reads the whole binlog, that is every site's rows. Until today the
 * panel gave them to the user of a site (every site, or the one chosen in the connector's form), so that site's PHP had
 * them too. Now the connector logs in with {@code cdc_...}: a user nobody else knows, with only what Debezium needs
 * (Debezium's documentation: SELECT, RELOAD, SHOW DATABASES, REPLICATION SLAVE, REPLICATION CLIENT), {@code SELECT}
 * only on the captured database, only from 127.0.0.1, a random password that only Kafka Connect holds. It goes when its
 * connector goes. For a MySQL on another machine the panel cannot create users: the form's user is used, and the check
 * says when it lacks those rights.
 *
 * <p>Since 19/12/2026 (MYSQL-ACCOUNT-CERTS.md stage 4) it logs in only with Debezium's certificate: {@code REQUIRE SUBJECT
 * '/CN=debezium/O=Panel/C=IT' AND ISSUER '<the panel's CA>'}. One process, Kafka Connect, holds every connector, so one
 * certificate for all of them is one trust boundary; the password alone, read from the connector's file, opens nothing.
 */
public final class DebeziumUser {

    private static final Logger LOGGER = Logger.getLogger(DebeziumUser.class.getName());

    /** The prefix of the users this class creates: only those are ever dropped by the panel. */
    static final String PREFIX = "cdc_";

    /** The subject of Debezium's client certificate (DebeziumTls), the one its users require. */
    public static final String CERT_SUBJECT = "/CN=debezium/O=Panel/C=IT";

    /**
     * What a connector's user requires: Debezium's certificate, signed by the CA whose subject is {@code issuer} (the
     * panel's, read by root). IllegalArgumentException for an issuer the clause cannot quote, null among them. Pure.
     */
    public static String clause(String issuer) {
        return MysqlAccountRequire.bound(CERT_SUBJECT, issuer);
    }

    /** A clause this class writes back as it was: one {@link MysqlAccountRequire#current} gives and MySQL takes. */
    private static final java.util.regex.Pattern WRITABLE = java.util.regex.Pattern.compile(
            "REQUIRE (NONE|SSL|X509)|REQUIRE (SUBJECT '/[A-Za-z0-9 _.,:=/@+-]{1,254}'( AND ISSUER '/[A-Za-z0-9 _.,:=/@+-]{1,254}')?"
            + "|ISSUER '/[A-Za-z0-9 _.,:=/@+-]{1,254}')");

    /**
     * Where the move to Kafka 4 saves the connectors' configurations (one {@code <date>/connector-<name>.json} each)
     * before it empties Kafka, to create them again afterwards.
     */
    public static final String BACKUP_ROOT = "/root/kafka-migration-backup";

    private DebeziumUser() {}

    /** True if the MySQL host is this machine: 127.0.0.1, localhost, or ::1 however it is written ([::1], 0:0:0:0:0:0:0:1). */
    public static boolean isLocal(String host) {
        return host != null && (host.equals("127.0.0.1") || host.equalsIgnoreCase("localhost")
                || "::1".equals(org.daemoxcp.web.util.HostLiteral.ipv6(host)));
    }

    /**
     * The host a connector and the panel's checks connect to: this machine as 127.0.0.1 (the connector's own user exists
     * only @'127.0.0.1'), an IPv6 address in brackets (it goes into a JDBC URL, Debezium's too), a name as it is.
     */
    public static String hostFor(String host) {
        return isLocal(host) ? "127.0.0.1" : org.daemoxcp.web.util.HostLiteral.forUrl(host);
    }

    /**
     * The user's name for a connector: cdc_, up to 15 characters of the database, an underscore and 12 hexadecimal
     * characters of the connector's full name (each connector its own user, two connectors of the same database too):
     * at most 32 characters, MySQL's limit. Pure.
     */
    static String nameFor(String connectorName, String database) {
        String base = database == null ? "" : database.replaceAll("[^A-Za-z0-9_]", "");
        if (base.length() > 15) base = base.substring(0, 15);
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(String.valueOf(connectorName).getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < 6; i++) hex.append(String.format("%02x", h[i]));
            return PREFIX + base + "_" + hex;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** True for a user this class creates (cdc_ followed by the shape of {@link #nameFor}). */
    public static boolean isOwn(String user) {
        return user != null && user.matches("cdc_[A-Za-z0-9_]{0,15}_[0-9a-f]{12}");
    }

    private static Connection root() throws java.sql.SQLException {
        return org.daemoxcp.web.db.MysqlLocal.root(org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword(), "");
    }

    /**
     * Creates the connector's user, or gives it a new password if it is there, bound to Debezium's certificate signed by
     * the CA whose subject is {@code issuer} (DebeziumTls.keystore gives it): {@code success}, {@code user},
     * {@code password} (for the connector's configuration only: never in a log nor towards the page), or {@code error}.
     */
    public static JSONObject create(String connectorName, String database, String issuer) {
        JSONObject r = new JSONObject();
        if (database == null || !database.matches("[A-Za-z0-9_$]{1,64}"))
            return r.put("success", false).put("error", "database");
        String require;
        try {
            require = clause(issuer);
        } catch (IllegalArgumentException e) {
            return r.put("success", false).put("error", "the CA's subject of Debezium's certificate not known");
        }
        String user = nameFor(connectorName, database);
        String password = randomPassword();
        String account = "`" + user + "`@'127.0.0.1'";
        try (Connection c = root(); Statement st = c.createStatement()) {
            try (PreparedStatement p = c.prepareStatement("CREATE USER IF NOT EXISTS " + account + " IDENTIFIED BY ? PASSWORD EXPIRE NEVER")) {
                p.setString(1, password);
                p.execute();
            }
            // Already there (the same connector created again): the new password.
            try (PreparedStatement p = c.prepareStatement("ALTER USER " + account + " IDENTIFIED BY ?")) {
                p.setString(1, password);
                p.execute();
            }
            st.execute("ALTER USER " + account + " " + require);
            st.execute("GRANT RELOAD, SHOW DATABASES, REPLICATION SLAVE, REPLICATION CLIENT ON *.* TO " + account);
            // That database only: _ and % are wildcards in a grant's database name (SiteMysqlHost.grantName, F5).
            st.execute("GRANT SELECT ON `" + SiteMysqlHost.grantName(database) + "`.* TO " + account);
            LOGGER.info("[DebeziumUser] DONE: " + user + "@127.0.0.1 for the connector " + connectorName + " (SELECT on " + database
                    + "; RELOAD, SHOW DATABASES, REPLICATION SLAVE, REPLICATION CLIENT), only with Debezium's certificate");
            return r.put("success", true).put("user", user).put("password", password);
        } catch (java.sql.SQLException e) {
            LOGGER.warning("[DebeziumUser] " + user + " not created: MySQL error " + e.getErrorCode());
            return r.put("success", false).put("error", "MySQL " + e.getErrorCode());
        }
    }

    /**
     * What one of this class's users requires now, in the words of {@link MysqlAccountRequire#current}; null when it is
     * not there, not this class's, or MySQL did not say.
     */
    public static String requiredNow(String user) {
        if (!isOwn(user)) return null;
        try (Connection c = root();
             PreparedStatement p = c.prepareStatement("SELECT ssl_type, CONVERT(x509_subject USING utf8mb4),"
                     + " CONVERT(x509_issuer USING utf8mb4), CONVERT(ssl_cipher USING utf8mb4) FROM mysql.user"
                     + " WHERE user = ? AND host = '127.0.0.1'")) {
            p.setString(1, user);
            try (java.sql.ResultSet rs = p.executeQuery()) {
                if (!rs.next()) return null;
                return MysqlAccountRequire.current(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4));
            }
        } catch (java.sql.SQLException e) {
            LOGGER.warning("[DebeziumUser] what " + user + " requires not read: MySQL error " + e.getErrorCode());
            return null;
        }
    }

    /**
     * One of this class's users made to require {@code clause} (Debezium's certificate, or what it required before, put
     * back): false when it is not this class's, the clause is not one this class writes, or MySQL refused.
     */
    public static boolean require(String user, String clause) {
        if (!isOwn(user) || clause == null || !WRITABLE.matcher(clause).matches()) return false;
        try (Connection c = root(); Statement st = c.createStatement()) {
            st.execute("ALTER USER `" + user + "`@'127.0.0.1' " + clause);
            return true;
        } catch (java.sql.SQLException e) {
            LOGGER.warning("[DebeziumUser] " + user + " not changed to " + clause + ": MySQL error " + e.getErrorCode());
            return false;
        }
    }

    /** Drops a user this class created, when its connector is deleted. Any other user is left alone. */
    public static boolean drop(String user) {
        if (!isOwn(user)) return false;
        try (Connection c = root(); Statement st = c.createStatement()) {
            st.execute("DROP USER IF EXISTS `" + user + "`@'127.0.0.1'");
            LOGGER.info("[DebeziumUser] DONE: " + user + "@127.0.0.1 dropped (its connector is not there)");
            return true;
        } catch (java.sql.SQLException e) {
            LOGGER.warning("[DebeziumUser] " + user + " not dropped: MySQL error " + e.getErrorCode());
            return false;
        }
    }

    /** The users of this class that no connector logs in with. Pure. */
    static java.util.List<String> unused(java.util.List<String> existing, java.util.Set<String> used) {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (String u : existing) if (isOwn(u) && !used.contains(u)) out.add(u);
        return out;
    }

    /**
     * At startup, once Connect has said which users its connectors log in with: the users of this class no connector
     * uses go (a creation that failed while Connect did not answer, Kafka reset or removed). Only those older than an
     * hour: a connector being created right now has its user before Connect knows it.
     */
    public static void dropUnused(java.util.Set<String> used) {
        // A connector saved before the move to Kafka 4 is created again from its file, with its user: kept, even when
        // the panel starts between the two (Connect then has no connectors at all).
        java.util.Set<String> keep = new java.util.HashSet<>(used);
        keep.addAll(usersInBackups(java.nio.file.Path.of(BACKUP_ROOT)));
        java.util.List<String> existing = new java.util.ArrayList<>();
        try (Connection c = root();
             PreparedStatement p = c.prepareStatement("SELECT user FROM mysql.user WHERE host = '127.0.0.1' AND user LIKE 'cdc\\_%'"
                     + " AND password_last_changed < NOW() - INTERVAL 1 HOUR");
             java.sql.ResultSet rs = p.executeQuery()) {
            while (rs.next()) existing.add(rs.getString(1));
        } catch (java.sql.SQLException e) {
            org.daemoxcp.web.db.MysqlLocal.notDone(LOGGER, "[DebeziumUser] the users of the connectors not checked", e);
            return;
        }
        for (String u : unused(existing, keep)) drop(u);
    }

    /**
     * When Kafka is uninstalled (KafkaUninstall) or reset (KafkaFullCleanup): every user of this class goes, of any
     * age, except those a saved backup of the connectors still names (the backups stay). How many were dropped; -1 when
     * MySQL did not say which there are (until 06/12/2026 that was 0 too, the same as none).
     */
    public static int dropAllOwn() {
        java.util.Set<String> keep = usersInBackups(java.nio.file.Path.of(BACKUP_ROOT));
        java.util.List<String> existing = new java.util.ArrayList<>();
        try (Connection c = root();
             PreparedStatement p = c.prepareStatement("SELECT user FROM mysql.user WHERE host = '127.0.0.1' AND user LIKE 'cdc\\_%'");
             java.sql.ResultSet rs = p.executeQuery()) {
            while (rs.next()) existing.add(rs.getString(1));
        } catch (java.sql.SQLException e) {
            org.daemoxcp.web.db.MysqlLocal.notDone(LOGGER, "[DebeziumUser] the users of the connectors not checked", e);
            return -1;
        }
        int dropped = 0;
        for (String u : unused(existing, keep)) if (drop(u)) dropped++;
        return dropped;
    }

    /** The database.user of every connector-*.json saved under root (one folder per backup). */
    static java.util.Set<String> usersInBackups(java.nio.file.Path root) {
        java.util.Set<String> out = new java.util.HashSet<>();
        if (!java.nio.file.Files.isDirectory(root)) return out;
        try (java.nio.file.DirectoryStream<java.nio.file.Path> backups = java.nio.file.Files.newDirectoryStream(root)) {
            for (java.nio.file.Path b : backups) {
                if (!java.nio.file.Files.isDirectory(b)) continue;
                try (java.nio.file.DirectoryStream<java.nio.file.Path> files = java.nio.file.Files.newDirectoryStream(b, "connector-*.json")) {
                    for (java.nio.file.Path f : files) {
                        try {
                            String u = new JSONObject(java.nio.file.Files.readString(f)).optString("database.user", "");
                            if (!u.isEmpty()) out.add(u);
                        } catch (Exception unreadable) {
                            // not a configuration: nothing to keep from it
                        }
                    }
                }
            }
        } catch (java.io.IOException e) {
            LOGGER.warning("[DebeziumUser] the saved connectors in " + root + " not read: " + e.getClass().getSimpleName());
        }
        return out;
    }

    /** 32 letters and digits from SecureRandom: nobody types it, only Kafka Connect holds it. */
    static String randomPassword() {
        String alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789";
        SecureRandom random = new SecureRandom();
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < 32; i++) b.append(alphabet.charAt(random.nextInt(alphabet.length())));
        return b.toString();
    }
}
