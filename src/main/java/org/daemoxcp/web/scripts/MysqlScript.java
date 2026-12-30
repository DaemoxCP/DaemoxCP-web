package org.daemoxcp.web.scripts;

import org.daemoxcp.web.util.LinkKept;
import java.io.File;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.*;

public class MysqlScript {

    private static final java.util.logging.Logger LOGGER = java.util.logging.Logger.getLogger(MysqlScript.class.getName());
    private String data;
    public boolean written = false;

    /** The MySQL it installs, as people name it. */
    public static final String VERSION = "8.4";

    /**
     * The variable of the environment that brings the root password (ServerSetup.script). Until 29/11/2026
     * it was the script's first argument: an argument is shown by ps to every user while the script runs (FreeBSD's
     * default lets every user see every process; the panel turns that off since group C), the environment of another
     * user's process is not (procstat -e refused, measured on the VM).
     */
    public static final String ROOT_PASSWORD_VARIABLE = "DAEMOXCP_MYSQL_ROOT_PASSWORD";

    public MysqlScript(){

        this.data = "#!/bin/sh\n" +
                "# MySQL Installation Script for FreeBSD 15\n" +
                "# sysrc: its new file beside rc.conf, not in /tmp: with the power gone right after, rc.conf would be empty.\n" +
                LinkKept.SYSRC +
                "\n" +
                "# The root password arrives in the environment, never as an argument (ps shows arguments), and leaves\n" +
                "# it at once: no program started below inherits it.\n" +
                "MYSQL_ROOT_PASSWORD=\"${" + ROOT_PASSWORD_VARIABLE + "}\"\n" +
                "unset " + ROOT_PASSWORD_VARIABLE + "\n" +
                "if [ -z \"${MYSQL_ROOT_PASSWORD}\" ]; then\n" +
                "    echo \"The MySQL root password did not arrive (" + ROOT_PASSWORD_VARIABLE + "): nothing was done.\"\n" +
                "    exit 1\n" +
                "fi\n" +
                "# Which version gets installed is decided by the script below, not by this line:\n" +
                "# writing a number here means that sooner or later it will be wrong.\n" +
                "\n" +
                "# Install MySQL packages, SQLite3 for panel database, and pv for SQL import progress\n" +
                "# The MySQL version is not hard-coded: if one is already installed it is kept\n" +
                "# (replacing it here would mean removing the database from under the server), otherwise\n" +
                "# new installations get 8.4, which is LTS. 8.0 is EOL: the port goes away\n" +
                "# after 2026-12-31.\n" +
                "MYSQL_VER=\"$(pkg query %n 2>/dev/null | grep -E '^mysql[0-9]+-server$' | head -1)\"\n" +
                "if [ -z \"${MYSQL_VER}\" ]; then\n" +
                "    MYSQL_PKGS=\"mysql84-server mysql84-client\"\n" +
                "    echo \"No MySQL installed: using 8.4 (LTS)\"\n" +
                "else\n" +
                "    MYSQL_PKGS=\"${MYSQL_VER} ${MYSQL_VER%-server}-client\"\n" +
                "    echo \"MySQL already installed: keeping ${MYSQL_VER}\"\n" +
                "fi\n" +
                "echo \"Installing ${MYSQL_PKGS}...\"\n" +
                "# Only what is missing: what is here stays at its version, protected (pkg lock) if it is.\n" +
                "MISSING=\"\"\n" +
                "for P in ${MYSQL_PKGS} sqlite3 pv; do pkg info -e \"$P\" || MISSING=\"${MISSING} $P\"; done\n" +
                "[ -z \"${MISSING}\" ] || pkg install -F -y ${MISSING} || exit 1\n" +
                "\n" +
                "# Before the package puts its files there: until 30/12/2026 they went into somebody's own linked folder.\n" +
                org.daemoxcp.web.util.LinkTarget.shell("/usr/local/etc/mysql", "/usr/local/etc/mysql/my.cnf") +
                "[ -z \"${MISSING}\" ] || pkg install -y ${MISSING}\n" +
                "\n" +
                "echo \"Installation complete.\"\n" +
                "echo \"Setting up ${MYSQL_PKGS%% *}...\"\n" +
                "\n" +
                "# Create MySQL config directory if needed\n" +
                "[ -d /usr/local/etc/mysql ] || mkdir -p /usr/local/etc/mysql\n" +
                "\n" +
                "# A my.cnf changed by hand: a copy of it stays beside the new one.\n" +
                "MYCNF=/usr/local/etc/mysql/my.cnf\n" +
                "MYCNF_KEPT=\"\"\n" +
                "if [ -s \"$MYCNF\" ] && ! cmp -s \"$MYCNF\" \"$MYCNF.sample\"; then\n" +
                "    MYCNF_KEPT=\"$MYCNF.before-install-$(date -u +%Y%m%dT%H%M%SZ)\"\n" +
                "    cp -p \"$MYCNF\" \"$MYCNF_KEPT\" && fsync \"$MYCNF_KEPT\" || exit 1\n" +
                "    echo \"Copy of the my.cnf of before: $MYCNF_KEPT\"\n" +
                "fi\n" +
                "\n" +
                "# InnoDB's memory: a quarter of the server's, between 128 MB (MySQL's own) and 1 GB, in steps of 128 MB. Until\n" +
                "# 28/12/2026 it was 1 GB whatever the server had. The MySQL page changes it.\n" +
                "BUFFER_POOL=$(( $(sysctl -n hw.physmem) / 1048576 / 4 / 128 * 128 ))\n" +
                "[ \"$BUFFER_POOL\" -ge 128 ] || BUFFER_POOL=128\n" +
                "[ \"$BUFFER_POOL\" -le 1024 ] || BUFFER_POOL=1024\n" +
                "\n" +
                "sed \"s/@BUFFER_POOL@/${BUFFER_POOL}M/\" > \"$MYCNF\" <<'MYCNF'\n" +
                "[mysqld]\n" +
                // Only this machine, and no X protocol: until 24/11/2026 this was 0.0.0.0, with 33060 open too
                // (MysqlListen moves the machines installed before).
                org.daemoxcp.web.system.MysqlListen.NETWORK_COMMENT + "\n" +
                "bind-address = 127.0.0.1\n" +
                "port = 3306\n" +
                org.daemoxcp.web.system.MysqlListen.MYSQLX_COMMENT + "\n" +
                "mysqlx = OFF\n" +
                "\n" +
                // Moved to conf.d/panel-ssl.cnf as soon as the installation ends (MysqlTlsConf.afterInstallation).
                org.daemoxcp.web.system.MysqlTlsConf.INSTALLED_COMMENT + "\n" +
                "ssl-ca=/home/panel/configurations_files/mysql/ssl/ca-cert.pem\n" +
                "ssl-cert=/home/panel/configurations_files/mysql/ssl/server-cert.pem\n" +
                "ssl-key=/home/panel/configurations_files/mysql/ssl/server-key.pem\n" +
                "require_secure_transport = OFF\n" +
                "\n" +
                "# Connection optimizations\n" +
                "max_connections = 500\n" +
                "max_allowed_packet = 64M\n" +
                "thread_cache_size = 128\n" +
                "\n" +
                "# InnoDB optimizations\n" +
                "innodb_buffer_pool_size = @BUFFER_POOL@\n" +
                "# Each committed transaction is on the disk before MySQL answers (MySQL's own default): with 2, faster, the\n" +
                "# last second could be lost with the power.\n" +
                "innodb_flush_log_at_trx_commit = 1\n" +
                "innodb_flush_method = O_DIRECT\n" +
                "innodb_redo_log_capacity = 512M\n" +
                "\n" +
                "# sql_mode is not set: MySQL's own, which is strict, is the one in use.\n" +
                org.daemoxcp.web.system.MysqlListen.SECURE_FILE_PRIV_COMMENT + "\n" +
                "secure-file-priv = NULL\n" +
                "\n" +
                "# Authentication. default_authentication_plugin was REMOVED in MySQL 8.4:\n" +
                "# leaving it in stops the server from starting. authentication_policy replaces it and\n" +
                "# exists since 8.0.27, so it works on both versions.\n" +
                "authentication_policy = caching_sha2_password\n" +
                "\n" +
                "# The binary log is on in MySQL's own settings too. It is what the changes are read from (Debezium, a\n" +
                "# replica, a restore up to a moment): kept 7 days, where MySQL would keep 30.\n" +
                "server-id = 1\n" +
                "log_bin = mysql-bin\n" +
                "binlog_format = ROW\n" +
                "binlog_row_image = FULL\n" +
                "# expire_logs_days was REMOVED in MySQL 8.2: it stops the server from starting. Its replacement\n" +
                "# binlog_expire_logs_seconds exists since 8.0.1. 604800 = 7 days.\n" +
                "binlog_expire_logs_seconds = 604800\n" +
                "# With the binary log, MySQL lets only an administrator create functions and triggers: with 1 the owner of\n" +
                "# a database can too, in their own database (many applications make some when they are installed).\n" +
                "log_bin_trust_function_creators = 1\n" +
                "\n" +
                "# Logging\n" +
                "slow_query_log = 1\n" +
                "long_query_time = 2\n" +
                "log_error = /var/log/mysql/error.log\n" +
                "\n" +
                "# Character set\n" +
                "character-set-server = utf8mb4\n" +
                "collation-server = utf8mb4_unicode_ci\n" +
                "\n" +
                "[client]\n" +
                "default-character-set = utf8mb4\n" +
                "MYCNF\n" +
                "if [ -n \"$MYCNF_KEPT\" ] && cmp -s \"$MYCNF\" \"$MYCNF_KEPT\"; then rm -f \"$MYCNF_KEPT\"; fi\n" +
                "\n" +
                "echo \"my.cnf written, InnoDB's memory ${BUFFER_POOL} MB\"\n" +
                "\n" +
                "# Create log directory\n" +
                "mkdir -p /var/log/mysql\n" +
                "chown mysql:mysql /var/log/mysql\n" +
                "\n" +
                "# Create SSL directory\n" +
                "SSL_DIR=/home/panel/configurations_files/mysql/ssl\n" +
                "echo \"Creating SSL directory: $SSL_DIR\"\n" +
                "mkdir -p $SSL_DIR\n" +
                "# mysqld (group mysql) must enter it to read its certificates, or MySQL starts without TLS; only root writes\n" +
                "chown root:mysql $SSL_DIR\n" +
                "chmod 750 $SSL_DIR\n" +
                "\n" +
                "echo \"Generating SSL certificates...\"\n" +
                "\n" +
                "# The CA's private key, 0600 from the start: written by the shell (> file) it was 0644 under the umask 022\n" +
                "# until the chmod below, readable meanwhile by the group mysql, which enters this folder; with it mysqld\n" +
                "# could sign a client certificate for any MySQL user. An old key removed first: its mode would stay.\n" +
                "rm -f $SSL_DIR/ca-key.pem\n" +
                "(umask 077 && openssl genrsa -out $SSL_DIR/ca-key.pem 2048)\n" +
                "if [ $? -ne 0 ]; then echo \"ERROR: Failed to generate CA key\"; exit 1; fi\n" +
                "\n" +
                "# Generate CA certificate\n" +
                "openssl req -new -x509 -nodes -days 7300 \\\n" +
                "    -key $SSL_DIR/ca-key.pem \\\n" +
                "    -out $SSL_DIR/ca-cert.pem \\\n" +
                "    -subj \"/CN=DaemoxCP-Web-CA\"\n" +
                "if [ $? -ne 0 ]; then echo \"ERROR: Failed to generate CA cert\"; exit 1; fi\n" +
                "\n" +
                "# Generate server key and CSR\n" +
                "openssl req -newkey rsa:2048 -nodes \\\n" +
                "    -keyout $SSL_DIR/server-key.pem \\\n" +
                "    -out $SSL_DIR/server-req.pem \\\n" +
                "    -subj \"/CN=DaemoxCP-Web-Server\"\n" +
                "if [ $? -ne 0 ]; then echo \"ERROR: Failed to generate server key\"; exit 1; fi\n" +
                "\n" +
                "# Generate server certificate signed by CA, with the names clients check it by: a site connects to\n" +
                "# 127.0.0.1 and checks that name (the databases page's lines); without them PHP refuses the server\n" +
                "echo '" + org.daemoxcp.web.system.MysqlSslDir.subjectAltName("") + "' > $SSL_DIR/server-ext.cnf\n" +
                "openssl x509 -req \\\n" +
                "    -in $SSL_DIR/server-req.pem \\\n" +
                "    -days 7300 \\\n" +
                "    -CA $SSL_DIR/ca-cert.pem \\\n" +
                "    -CAkey $SSL_DIR/ca-key.pem \\\n" +
                "    -set_serial 01 \\\n" +
                "    -extfile $SSL_DIR/server-ext.cnf \\\n" +
                "    -out $SSL_DIR/server-cert.pem\n" +
                "if [ $? -ne 0 ]; then echo \"ERROR: Failed to generate server cert\"; exit 1; fi\n" +
                "\n" +
                "# Clean up the request and its names\n" +
                "rm -f $SSL_DIR/server-req.pem $SSL_DIR/server-ext.cnf\n" +
                "\n" +
                "# Root's files: mysqld reads the certificates and its key through the group mysql; the CA's key\n" +
                "# signs client certificates and only root uses it (the panel's MysqlSslDir keeps them so at every start)\n" +
                "chown root:mysql $SSL_DIR/ca-cert.pem $SSL_DIR/server-cert.pem $SSL_DIR/server-key.pem\n" +
                "chmod 644 $SSL_DIR/ca-cert.pem $SSL_DIR/server-cert.pem\n" +
                "chmod 640 $SSL_DIR/server-key.pem\n" +
                "chown root:wheel $SSL_DIR/ca-key.pem\n" +
                "chmod 600 $SSL_DIR/ca-key.pem\n" +
                "\n" +
                "# Verify certificates\n" +
                "echo \"Verifying SSL certificates...\"\n" +
                "openssl verify -CAfile $SSL_DIR/ca-cert.pem $SSL_DIR/server-cert.pem\n" +
                "if [ $? -eq 0 ]; then\n" +
                "    echo \"SSL certificates verified successfully!\"\n" +
                "else\n" +
                "    echo \"WARNING: SSL certificate verification failed\"\n" +
                "fi\n" +
                "\n" +
                "# List generated files\n" +
                "echo \"SSL files created:\"\n" +
                "ls -la $SSL_DIR/\n" +
                "\n" +
                "# MySQL's data folder, with root's password in it from the first moment (security review 01/12/2026, F59: it was\n" +
                "# set five seconds after the first start, and anyone could log in as root meanwhile).\n" +
                MysqlDataFolder.SHELL +
                "MYSQL_DATA=/var/db/mysql\n" +
                "make_mysql_data || exit 1\n" +
                "# The data folder mysql's and its group's, as mysql_tmpdir and mysql_secure: nobody else lists the databases\n" +
                "# (ServiceDataFolders, at every start).\n" +
                "chmod 750 /var/db/mysql\n" +
                "\n" +
                "# Only now does MySQL start with the server: its root has the password. Before, a restart halfway would have\n" +
                "# made FreeBSD's rc prepare an empty MySQL by itself, whose root has none.\n" +
                "sysrc mysql_enable=YES\n" +
                "\n" +
                "# Start MySQL service\n" +
                "service mysql-server start\n" +
                "\n" +
                "# Wait for MySQL to be ready\n" +
                "mysql_answers || true\n" +
                "\n" +
                "# Check MySQL service status\n" +
                "service mysql-server status\n" +
                "echo \"MySQL setup complete. Please check the status above.\"\n" +
                "\n" +
                "echo \"Performing secure installation...\"\n" +
                "\n" +
                "# Only MySQL's own process may answer on its socket (security review 01/12/2026): while MySQL is down anyone\n" +
                "# can create /tmp/mysql.sock, and root's new password must not go to them. sockstat says who listens.\n" +
                "MYSQL_SOCK=$(/usr/local/bin/my_print_defaults client mysql | sed -n 's/^--socket=//p' | tail -1)\n" +
                "[ -n \"$MYSQL_SOCK\" ] || MYSQL_SOCK=/tmp/mysql.sock\n" +
                "MYSQL_LISTENERS=$(sockstat -luw | while read -r who cmd pid fd proto addr rest; do\n" +
                "    [ \"$addr\" = \"$MYSQL_SOCK\" ] && echo \"$who\"; done | sort -u)\n" +
                "if [ \"$MYSQL_LISTENERS\" != \"mysql\" ]; then\n" +
                "    [ -n \"$MYSQL_LISTENERS\" ] || mysql_words\n" +
                "    echo \"ERROR: $MYSQL_SOCK is not MySQL's (listening: ${MYSQL_LISTENERS:-nobody}): root's password is not sent\"\n" +
                "    exit 1\n" +
                "fi\n" +
                "\n" +
                "# Check if we can connect without password (fresh install)\n" +
                "if mysql --protocol=SOCKET --socket=\"$MYSQL_SOCK\" -u root -e \"SELECT 1\" >/dev/null 2>&1; then\n" +
                "    echo \"Fresh installation detected, configuring security...\"\n" +
                "    mysql --protocol=SOCKET --socket=\"$MYSQL_SOCK\" -u root <<EOF\n" +
                "-- Set root password with caching_sha2_password\n" +
                "ALTER USER 'root'@'localhost' IDENTIFIED WITH caching_sha2_password BY '$MYSQL_ROOT_PASSWORD';\n" +
                "\n" +
                "-- Remove anonymous users\n" +
                "DELETE FROM mysql.user WHERE User='';\n" +
                "\n" +
                "-- Disallow root login remotely\n" +
                "DELETE FROM mysql.user WHERE User='root' AND Host NOT IN ('localhost', '127.0.0.1', '::1');\n" +
                "\n" +
                "-- Remove test database\n" +
                "DROP DATABASE IF EXISTS test;\n" +
                "DELETE FROM mysql.db WHERE Db='test' OR Db='test\\\\_%%';\n" +
                "\n" +
                "-- Reload privilege tables\n" +
                "FLUSH PRIVILEGES;\n" +
                "EOF\n" +
                "    echo \"Secure installation completed.\"\n" +
                "else\n" +
                "    echo \"MySQL's root already has its password (given when the data folder was made, or before).\"\n" +
                "    echo \"Skipping secure installation (already secured).\"\n" +
                "    echo \"To change the root password, use: mysql -u root -p\"\n" +
                "fi\n" +
                "\n" +
                "# Restart MySQL to apply changes\n" +
                "service mysql-server restart\n" +
                "echo \"MySQL has been restarted with the new configuration.\"\n" +
                "\n" +
                "# NOTE: Panel database is updated by Java after script completion\n" +
                "\n" +
                "echo \"\"\n" +
                "echo \"=============================================\"\n" +
                "echo \"MySQL Installation Complete: ${MYSQL_PKGS}\"\n" +
                "echo \"=============================================\"\n";
    }

    public String getScriptContent() {
        return this.data;
    }

    public void write_file() {
        try {
            // Get the JAR file directory
            String jarDir = getJarDirectory();
            String directoryName = jarDir + "/install_scripts";
            String fileName = directoryName + "/install_mysql.sh";
            Path directoryPath = Paths.get(directoryName);
            Path filePath = Paths.get(fileName);

            // Create the directory if it doesn't exist
            Files.createDirectories(directoryPath);

            // Another file under the name, never this one emptied: an installation at work is reading it (29/12/2026)
            org.daemoxcp.web.system.AtomicReplace.text(filePath, this.data, "rwx------");
            this.written = true;
        } catch (IOException | URISyntaxException e) {
            LOGGER.log(java.util.logging.Level.WARNING, "An error occurred while writing the file: " + e.getMessage(), e);
        }
    }

    private String getJarDirectory() throws URISyntaxException {
        String jarPath = org.daemoxcp.web.scripts.MysqlScript.class.getProtectionDomain().getCodeSource().getLocation().toURI().getPath();
        return new File(jarPath).getParent();
    }
}