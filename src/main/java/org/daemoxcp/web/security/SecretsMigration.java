package org.daemoxcp.web.security;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * At startup: the secrets that were in clear text in the panel's database.
 *
 *  - the MySQL root password (config.panel_mysql_password), the SMTP server password
 *    (`settings.smtp_password`) and the panel's TLS private key (config.panel_ssl_cert_key)
 *    move to the secrets file and stay empty in the database; on an already running server this
 *    happens at the first start of the new version;
 *  - the passwords of the MySQL users, those of the Kafka presets and the Cloudflare tokens are
 *    still needed by the panel: they stay in the database, but encrypted (DataCrypto).
 * Every step checks first: repeating it changes nothing.
 */
public final class SecretsMigration {

    private static final Logger LOGGER = Logger.getLogger(SecretsMigration.class.getName());

    static Supplier<Connection> connection = () -> org.daemoxcp.web.Main.dbManager.get_connection();

    private SecretsMigration() {}

    public static void run() {
        moveToSecretsFile("SELECT panel_mysql_password FROM config ORDER BY id LIMIT 1",
                "UPDATE config SET panel_mysql_password = ''", PanelSecrets.MYSQL_ROOT_PASSWORD);
        // The settings table under its current name first: on a panel that never ran this version the SMTP password
        // is still in the table with its earlier name.
        org.daemoxcp.web.db.DatabaseManager.migrateLegacySettings(connection.get());
        moveToSecretsFile("SELECT value FROM settings WHERE name = 'smtp_password'",
                "DELETE FROM settings WHERE name = 'smtp_password'", PanelSecrets.SMTP_PASSWORD);
        moveToSecretsFile("SELECT panel_ssl_cert_key FROM config ORDER BY id LIMIT 1",
                "UPDATE config SET panel_ssl_cert_key = ''", PanelSecrets.PANEL_TLS_KEY);
        encryptColumn("SELECT id, password FROM mysql_users", "UPDATE mysql_users SET password = ? WHERE id = ?");
        encryptColumn("SELECT id, db_password FROM kafka_presets", "UPDATE kafka_presets SET db_password = ? WHERE id = ?");
        encryptColumn("SELECT id, api_token FROM cf_accounts", "UPDATE cf_accounts SET api_token = ? WHERE id = ?");
    }

    private static void moveToSecretsFile(String select, String clear, String name) {
        Connection c = connection.get();
        String value;
        try (PreparedStatement p = c.prepareStatement(select); ResultSet r = p.executeQuery()) {
            value = r.next() ? r.getString(1) : null;
        } catch (SQLException e) {
            return; // table or column missing: nothing to move
        }
        if (value == null || value.isEmpty()) return;
        // This version no longer writes to the database: a value there was written by an earlier
        // version, after the last move, and it is the most recent one.
        try {
            PanelSecrets.set(name, value);
        } catch (RuntimeException e) {
            LOGGER.log(Level.WARNING, "Secrets file not writable: " + name + " stays in the database for now", e);
            return;
        }
        if (value.equals(PanelSecrets.get(name))) {
            try (PreparedStatement p = c.prepareStatement(clear)) {
                p.executeUpdate();
                LOGGER.info("Secret " + name + " moved from the database to the secrets file");
            } catch (SQLException e) {
                LOGGER.log(Level.WARNING, "Secret " + name + " copied but not cleared from the database", e);
            }
        }
    }

    private static void encryptColumn(String select, String update) {
        Connection c = connection.get();
        List<Object[]> plain = new ArrayList<>();
        try (PreparedStatement p = c.prepareStatement(select); ResultSet r = p.executeQuery()) {
            while (r.next()) {
                String v = r.getString(2);
                if (v != null && !v.isEmpty() && !DataCrypto.isEncrypted(v)) plain.add(new Object[]{r.getLong(1), v});
            }
        } catch (SQLException e) {
            return; // the table is missing
        }
        for (Object[] row : plain) {
            try (PreparedStatement u = c.prepareStatement(update)) {
                u.setString(1, DataCrypto.encrypt((String) row[1]));
                u.setLong(2, (Long) row[0]);
                u.executeUpdate();
            } catch (SQLException e) {
                LOGGER.log(Level.WARNING, "Value not encrypted (" + update.substring(7, update.indexOf(' ', 7)) + " id " + row[0] + ")", e);
            }
        }
        if (!plain.isEmpty()) LOGGER.info("Encrypted " + plain.size() + " stored secret(s) in " + update.substring(7, update.indexOf(' ', 7)));
    }
}
