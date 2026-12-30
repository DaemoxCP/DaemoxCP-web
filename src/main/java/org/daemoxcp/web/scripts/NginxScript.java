package org.daemoxcp.web.scripts;

import org.daemoxcp.web.util.LinkKept;
import java.io.File;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.*;

public class NginxScript {

    private static final java.util.logging.Logger LOGGER = java.util.logging.Logger.getLogger(NginxScript.class.getName());
    private String data;
    public boolean written = false;

    public NginxScript() {
        this.data = "#!/bin/sh\n# Its new file beside rc.conf, not in /tmp: with the power gone right after, rc.conf would be empty.\n" + LinkKept.SYSRC + """
set -e

# Plain text: FreeBSD's sh echo prints "\\033[...]" as it is (measured on a clean install), and the output is read in
# the console and in logs alike.
log_info() {
    echo "[INFO] $1"
}

log_success() {
    echo "[SUCCESS] $1"
}

log_warning() {
    echo "[WARNING] $1"
}

log_error() {
    echo "[ERROR] $1"
}

check_command() {
    if [ $? -eq 0 ]; then
        log_success "$1"
    else
        log_error "$1 - FAILED"
        exit 1
    fi
}

# No argument: until 28/11/2026 it asked for a base folder where it made nginx_default/public_html with a
# phpinfo() file and nginx_default/errors, a web root that no server of nginx.conf ever served (only the sites'
# virtual hosts are included): a phpinfo() page shows the server's versions to whoever reaches it.
# The same folder where the panel writes the virtual hosts (VirtualHost.VHOSTS): before, this was
# /home/panel/admin/vhosts, and nginx loaded none of the sites created by the panel.
VHOSTS_DIR="/home/panel/configurations_files/vhosts"

echo ""
echo "=============================================="
echo "   NGINX Installation Script (PHP: in its jail)"
echo "   FreeBSD 15"
echo "=============================================="
echo ""

log_info "Vhosts directory: $VHOSTS_DIR"
echo ""

# ==================== DIRECTORIES ====================
log_info "Creating directories..."

mkdir -p "$VHOSTS_DIR"
check_command "Created vhosts directory: $VHOSTS_DIR"


echo ""

# ==================== NGINX ====================
log_info "Installing NGINX, SQLite3 and additional tools..."

# Only what is missing: what is here stays at its version, protected (pkg lock) if it is. Versions change on the panel's
# Updates page. Until 28/12/2026 installing nginx again stopped here, on "nginx is locked and may not be modified".
install_missing() {
    MISSING=""
    for P in "$@"; do pkg info -e "$P" || MISSING="$MISSING $P"; done
    # Downloaded first, and somebody's linked folder given up before the package puts its own files in it. Until 30/12/2026
    # they went into theirs, beside what they keep there.
    [ -z "$MISSING" ] || pkg install -F -y $MISSING || return 1
@LINKS@
    [ -z "$MISSING" ] || pkg install -y $MISSING
}
# Only what the panel uses: SQLite's program for whoever wants to look at the panel's database, zip for the file manager.
# Until 28/12/2026 also python3 and dotnet-host, which were there only to have their line in the versions list.
install_missing nginx sqlite3 zip
check_command "NGINX, SQLite3 and ZIP packages installed"

sysrc nginx_enable=YES
check_command "NGINX enabled at boot"

# Create main NGINX configuration
log_info "Creating NGINX main configuration..."

# A configuration of before that is not the package's: a copy of it stays beside the new one, unless they are the same.
NGINX_KEPT=""
if [ -f /usr/local/etc/nginx/nginx.conf ] && ! cmp -s /usr/local/etc/nginx/nginx.conf /usr/local/etc/nginx/nginx.conf-dist; then
    NGINX_KEPT="/usr/local/etc/nginx/nginx.conf.before-install-$(date -u +%Y%m%dT%H%M%SZ)"
    cp -p /usr/local/etc/nginx/nginx.conf "$NGINX_KEPT" && fsync "$NGINX_KEPT"
    check_command "Copy of the nginx.conf of before: $NGINX_KEPT"
fi
cat > /usr/local/etc/nginx/nginx.conf << 'NGINXEOF'
@NGINX_CONF@NGINXEOF
if [ -n "$NGINX_KEPT" ] && cmp -s /usr/local/etc/nginx/nginx.conf "$NGINX_KEPT"; then
    rm -f "$NGINX_KEPT"
    log_info "It is the same as the one of before: no copy is needed"
fi
mkdir -p /usr/local/etc/nginx/daemoxcp-http.d
check_command "NGINX main configuration created"

# Create log directory: root's, as nginx's master opens the logs there as root (a folder of www's would let www put a
# link where root writes); the logs themselves are given to www by nginx when it reopens them
mkdir -p /var/log/nginx
chown root:wheel /var/log/nginx
chmod 755 /var/log/nginx
check_command "NGINX log directory created"

# Test NGINX configuration
log_info "Testing NGINX configuration..."
nginx -t
check_command "NGINX configuration test"

# Start NGINX
log_info "Starting NGINX..."
service nginx start || service nginx restart
check_command "NGINX started"

echo ""

# ==================== PHP ====================
# No PHP on the server (PHP-JAILS.md stage 7): the panel makes the default version's jail right after this script, and
# every site's PHP runs in the jail of its version.

echo ""
echo "=============================================="
log_success "Installation completed!"
echo "=============================================="
echo ""
echo "NGINX configuration: /usr/local/etc/nginx/nginx.conf"
echo "NGINX vhosts: $VHOSTS_DIR"
echo ""
echo "Services:"
echo "  service nginx status"
echo ""

# NOTE: Panel database is updated by Java after script completion
""".replace("@NGINX_CONF@", NGINX_CONF)
                .replace("@LINKS@", org.daemoxcp.web.util.LinkTarget.shell("/usr/local/etc/nginx", "/usr/local/etc/nginx/nginx.conf"));
    }

    /**
     * The panel's nginx.conf, the only copy: the installer writes it, and the NGINX health page writes it again when it
     * finds it empty (until 05/12/2026 that page had a second copy, without the user www and the panel's include folder).
     */
    public static final String NGINX_CONF = """
user www;
worker_processes auto;
error_log /var/log/nginx/error.log;
pid /var/run/nginx.pid;

events {
    worker_connections 1024;
    use kqueue;
    multi_accept on;
}

http {
    include mime.types;
    default_type application/octet-stream;

    # Logging
    log_format main '$remote_addr - $remote_user [$time_local] "$request" '
                    '$status $body_bytes_sent "$http_referer" '
                    '"$http_user_agent" "$http_x_forwarded_for"';
    access_log /var/log/nginx/access.log main;

    # Performance
    sendfile on;
    tcp_nopush on;
    tcp_nodelay on;
    keepalive_timeout 65;
    types_hash_max_size 2048;
    server_tokens off;

    # Gzip compression
    gzip on;
    gzip_vary on;
    gzip_proxied any;
    gzip_comp_level 6;
    gzip_types text/plain text/css text/xml application/json application/javascript application/xml application/xml+rss text/javascript;

    # Client body size
    client_max_body_size 64M;

    # Include virtual hosts
    include /home/panel/configurations_files/vhosts/*.conf;
    # The panel's own files of the http block: the visitors' address behind Cloudflare (NginxRealIp), the default
    # server for 443 (DefaultTlsServer), port 80 sending every name to https:// while Settings' switch is on (HttpRedirect)
    include /usr/local/etc/nginx/daemoxcp-http.d/*.conf;
}
""";

    public String getScriptContent() {
        return this.data;
    }

    public void write_file() {
        try {
            String jarDir = getJarDirectory();
            String directoryName = jarDir + "/install_scripts";
            String fileName = directoryName + "/install_nginx_php.sh";
            Path directoryPath = Paths.get(directoryName);
            Path filePath = Paths.get(fileName);

            Files.createDirectories(directoryPath);
            // Another file under the name, never this one emptied: an installation at work is reading it (29/12/2026)
            org.daemoxcp.web.system.AtomicReplace.text(filePath, this.data, "rwx------");
            this.written = true;
        } catch (IOException | URISyntaxException e) {
            LOGGER.log(java.util.logging.Level.WARNING, "An error occurred while writing the file: " + e.getMessage(), e);
        }
    }

    private String getJarDirectory() throws URISyntaxException {
        String jarPath = NginxScript.class.getProtectionDomain().getCodeSource().getLocation().toURI().getPath();
        return new File(jarPath).getParent();
    }
}
