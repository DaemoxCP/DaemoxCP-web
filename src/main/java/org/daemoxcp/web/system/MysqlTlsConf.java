package org.daemoxcp.web.system;

import org.daemoxcp.web.util.FileText;
import org.daemoxcp.web.util.Shell;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;

/**
 * MySQL's TLS configuration as the panel writes it (conf.d/panel-ssl.cnf, MysqlTlsActions.configureMysqlSsl), and my.cnf
 * (MysqlConfigApi), readable by mysqld. mysqld reads its option files as the mysql user: a file of the !includedir it cannot read stops the whole
 * directive, and MySQL starts with certificates it makes for itself in its data folder, which no client checking the
 * panel's CA accepts (Debezium, the site users' clients, the mysql client with --ssl-mode=VERIFY_CA).
 *
 * Until 05/12/2026 the file was written with Files.writeString: a new one took the panel's umask (077, ChildUmaskTest)
 * and was root's alone. After "Save" on the MySQL TLS page of a server whose my.cnf held the TLS lines (the
 * installation's), MySQL's next start dropped the panel's TLS without a word (measured on the VM: "Permission denied"
 * in MySQL's error log, MySQL_Server_8.4.13_Auto_Generated_Server_Certificate on port 3306).
 */
public final class MysqlTlsConf {

    private static final Logger LOGGER = Logger.getLogger(MysqlTlsConf.class.getName());

    /** root's, read by mysqld: only paths and require_secure_transport in it, never a secret (as my.cnf). */
    public static final String RIGHTS = "rw-r--r--";
    /** A folder made for it: mysqld goes in to read it. */
    public static final String FOLDER_RIGHTS = "rwxr-xr-x";
    static final Duration STATUS = Duration.ofSeconds(15);
    static final Duration START = Duration.ofMinutes(3);

    private MysqlTlsConf() {}

    /** The file written in one step (AtomicReplace), root's, with RIGHTS; its folders made with FOLDER_RIGHTS if missing. */
    public static void write(Path file, String text) throws IOException {
        folder(file.toAbsolutePath().getParent());
        AtomicReplace.text(file, text, RIGHTS);
    }

    /**
     * These settings in the file, in place of the ones it has; what else an administrator wrote there stays, and so do its rights when
     * mysqld can read it. A list of revoked certificates that is not given stays when its file is there: without the file MySQL has no TLS.
     */
    public static void set(Path file, Map<String, String> settings) throws IOException {
        folder(file.toAbsolutePath().getParent());
        String before = Files.isRegularFile(file) ? FileText.read(file) : "", list = settings(before).get("ssl-crl");
        Map<String, String> now = new LinkedHashMap<>(settings);
        if (now.get("ssl-crl") == null && list != null && Files.isRegularFile(Path.of(list))) now.remove("ssl-crl");
        String after = with(before, now);
        if (!after.equals(before)) AtomicReplace.textKeepingRights(file, after, RIGHTS);
        readable(file);
    }

    /** A file of MySQL's with these settings in [mysqld], each in the place of the one it has, or after the others; one without a value goes. Pure. */
    static String with(String text, Map<String, String> settings) {
        Map<String, String> left = new LinkedHashMap<>(), names = new java.util.HashMap<>();
        settings.forEach((k, v) -> { names.put(key(k), k); if (v != null) left.put(k, v); });
        List<String> out = new java.util.ArrayList<>();
        boolean mysqld = false;
        int end = -1;
        for (String raw : text.isEmpty() ? new String[0] : text.replaceFirst("\\n$", "").split("\n", -1)) {
            String l = raw.strip();
            if (l.startsWith("[")) mysqld = l.replaceFirst("\\s*[#;].*$", "").equals("[mysqld]");
            else if (mysqld && !l.startsWith("#") && !l.startsWith(";")) {
                String k = names.get(key(l.split("=", 2)[0]));
                if (k != null) {
                    String v = left.remove(k);
                    if (v == null) continue;
                    raw = l.contains("=") && l.split("=", 2)[1].strip().equals(v) ? raw : k + "=" + v;
                }
            }
            out.add(raw);
            if (mysqld && !l.isEmpty()) end = out.size();
        }
        if (!left.isEmpty()) {
            if (end < 0) {
                out.add("[mysqld]");
                end = out.size();
            }
            out.addAll(end, left.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).toList());
        }
        return String.join("\n", out) + "\n";
    }

    private static String key(String name) { return name.strip().toLowerCase(java.util.Locale.ROOT).replace('_', '-').replaceFirst("^loose-", ""); }

    /** The folder and the ones above it that are missing, each with FOLDER_RIGHTS (Files.createDirectories: the umask's). */
    static void folder(Path dir) throws IOException {
        if (dir == null || Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return;
        folder(dir.getParent());
        Files.createDirectory(dir);
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString(FOLDER_RIGHTS));
    }

    /**
     * The file as mysqld must find it: root's file without read for mysqld (neither others, nor the group when it is
     * mysql) given RIGHTS. What was done, or null when nothing; never a link, never a file of another owner.
     */
    public static String readable(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return null;
        PosixFileAttributes a = Files.readAttributes(file, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!"root".equals(a.owner().getName())) return null;   // not the panel's: left as it is
        Set<PosixFilePermission> p = a.permissions();
        if (p.contains(PosixFilePermission.OTHERS_READ)) return null;
        if (p.contains(PosixFilePermission.GROUP_READ) && "mysql".equals(a.group().getName())) return null;
        // /usr/local/etc/mysql/conf.d is root's: nobody else can put a link there between the look and the change.
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString(RIGHTS));
        return file + " " + PosixFilePermissions.toString(p) + " -> " + RIGHTS + " (mysqld could not read it)";
    }

    /** What of TLS the file names in [mysqld], as mysqld reads it: ssl-ca, ssl-cert, ssl-key, ssl-crl, require-secure-transport. */
    static Map<String, String> settings(String text) {
        Map<String, String> m = new LinkedHashMap<>();
        boolean mysqld = false;
        for (String raw : text.split("\n")) {
            String l = raw.trim();
            if (l.startsWith("[")) { mysqld = l.equals("[mysqld]"); continue; }
            if (!mysqld || l.isEmpty() || l.startsWith("#") || l.startsWith(";")) continue;
            int eq = l.indexOf('=');
            if (eq < 0) continue;
            String k = l.substring(0, eq).trim().replace('_', '-'), v = l.substring(eq + 1).trim();
            if (List.of("ssl-ca", "ssl-cert", "ssl-key", "ssl-crl", "require-secure-transport").contains(k)) m.put(k, v);
        }
        return m;
    }

    static boolean on(String v) {
        return v != null && (v.equalsIgnoreCase("ON") || v.equals("1") || v.equalsIgnoreCase("TRUE"));
    }

    /** The installation's comment above its TLS lines in my.cnf (MysqlScript), and what is left in their place. */
    public static final String INSTALLED_COMMENT = "# SSL Configuration";
    public static final String MOVED_COMMENT = "# MySQL's TLS: in conf.d/panel-ssl.cnf, written by DaemoxCP Web";
    static final String CONF = "panel-ssl.cnf";

    /** my.cnf without its TLS lines (the certificates', the CRL's, require_secure_transport), which panel-ssl.cnf holds. Pure. */
    public static String withoutTls(String cnf) {
        return cnf.replaceAll("(?m)^\\s*ssl[-_](ca|cert|key|crl)\\s*=.*\\n?", "")
                .replaceAll("(?m)^\\s*require_secure_transport\\s*=.*\\n?", "")
                .replace(INSTALLED_COMMENT + "\n", MOVED_COMMENT + "\n");
    }

    /**
     * The TLS lines the installation writes in my.cnf (MysqlScript: the panel's CA and server certificate) moved to the
     * panel's own file, conf.d/panel-ssl.cnf, as the SSL page's "Save" does. Until 27/12/2026 only that button made the
     * file: on a server where nobody had pressed it the list of revoked certificates never reached MySQL (MysqlCrl looks
     * for the file), so a certificate revoked, or replaced, still opened a connection, and the start's other steps on
     * MySQL's certificate were skipped. The same settings in another file: MySQL is not restarted.
     *
     * <p>Each step leaves settings MySQL can start with (the folder included, then the file with the same lines, then
     * my.cnf without them), and the next start ends what a power cut left halfway. What was done, or null when my.cnf
     * does not name the panel's certificates (moved already, or not the panel's).
     */
    static String ownFile() throws IOException {
        Path cnf = MysqlSocket.myCnf();
        if (cnf == null) return null;
        Map<String, String> had = settings(FileText.read(cnf));
        Path ssl = MysqlSslDir.path();
        for (String[] f : new String[][]{{"ssl-ca", "ca-cert.pem"}, {"ssl-cert", "server-cert.pem"}, {"ssl-key", "server-key.pem"}})
            if (!ssl.resolve(f[1]).toString().equals(had.get(f[0]))) return null;
        Path dir = MysqlSocket.confDirMade(line -> LOGGER.info("[MysqlTlsConf] " + line));
        Path conf = dir.resolve(CONF);
        if (Files.isSymbolicLink(conf)) throw new IOException(conf + " is a link");
        if (!Files.exists(conf, LinkOption.NOFOLLOW_LINKS))
            write(conf, "[mysqld]\nssl-ca=" + had.get("ssl-ca") + "\nssl-cert=" + had.get("ssl-cert") + "\nssl-key=" + had.get("ssl-key")
                    + "\nrequire_secure_transport=" + (on(had.get("require-secure-transport")) ? "ON" : "OFF") + "\n");
        org.daemoxcp.web.handlers.mysql.MysqlConfigApi.writeMyCnf(cnf, withoutTls(FileText.read(cnf)));
        return "MySQL's TLS settings moved from " + cnf + " to " + conf + ", the same ones: MySQL not restarted";
    }

    /**
     * Right after MySQL's installation from the terminal menu (Main): its TLS settings in the panel's own file, then
     * {@code socket} (MySQL's socket to its folder, which restarts it), and only then the list of revoked certificates
     * given to the MySQL that runs, as the start does. A failure is said in the log and tried again at the next start.
     *
     * <p>The order matters: with MySQL installed again the panel's file for the socket is there already, and the MySQL
     * just installed is not on that socket before the restart. The list, given before it, reached nobody and waited for
     * the panel's next start (found by the release round of 1.0.6, 27/12/2026).
     */
    public static void afterInstallation(Runnable socket) {
        try {
            String moved = ownFile();
            if (moved != null) LOGGER.info("[MysqlTlsConf] DONE: " + moved);
        } catch (Exception e) {
            LOGGER.warning("[MysqlTlsConf] MySQL's TLS settings not moved to the panel's own file, tried again at the next start: " + e.getMessage());
        }
        socket.run();
        MysqlCrl.ensureAtBoot();
    }

    /** The variables of the running server, by the file's names; null for one MySQL has none of. */
    static Map<String, String> running(Statement st) throws SQLException {
        Map<String, String> had = new LinkedHashMap<>();
        try (ResultSet rs = st.executeQuery("SELECT @@GLOBAL.ssl_ca, @@GLOBAL.ssl_cert, @@GLOBAL.ssl_key, @@GLOBAL.ssl_crl, "
                + "@@GLOBAL.require_secure_transport")) {
            rs.next();
            had.put("ssl-ca", rs.getString(1));
            had.put("ssl-cert", rs.getString(2));
            had.put("ssl-key", rs.getString(3));
            had.put("ssl-crl", rs.getString(4));
            had.put("require-secure-transport", rs.getString(5));
        }
        return had;
    }

    /** The four files of TLS given to the running server (DEFAULT for one not named), not yet loaded. */
    static void set(Connection c, Map<String, String> files) throws SQLException {
        for (String name : List.of("ssl-ca", "ssl-cert", "ssl-key", "ssl-crl")) {
            String variable = name.replace('-', '_');
            String v = files.get(name);
            if (v == null || v.isEmpty()) {
                try (Statement st = c.createStatement()) { st.execute("SET GLOBAL " + variable + " = DEFAULT"); }
            } else {
                try (PreparedStatement ps = c.prepareStatement("SET GLOBAL " + variable + " = ?")) {
                    ps.setString(1, v);
                    ps.execute();
                }
            }
        }
    }

    /**
     * The running server given the TLS the file names when it runs with another (it started when it could not read the
     * file, or the file was set right after its start): its four files set and ALTER INSTANCE RELOAD TLS, then
     * require_secure_transport, without a restart: what its next start would do. If MySQL refuses the files, the ones it
     * had are put back (RELOAD TLS keeps the TLS it had when it fails). What was done, or null when nothing was to do.
     */
    static String applyRunning(Connection c, Map<String, String> want) throws SQLException {
        if (!want.containsKey("ssl-ca") || !want.containsKey("ssl-cert") || !want.containsKey("ssl-key")) return null;
        try (Statement st = c.createStatement()) {
            Map<String, String> had = running(st);
            boolean sameFiles = true;
            for (String name : List.of("ssl-ca", "ssl-cert", "ssl-key", "ssl-crl")) {
                String w = want.getOrDefault(name, ""), h = had.get(name) == null ? "" : had.get(name);
                if (!w.equals(h)) sameFiles = false;
            }
            boolean wantSecure = on(want.get("require-secure-transport")), hadSecure = on(had.get("require-secure-transport"));
            if (sameFiles && wantSecure == hadSecure) return null;
            List<String> done = new ArrayList<>();
            if (!sameFiles) {
                try {
                    set(c, want);
                    st.execute("ALTER INSTANCE RELOAD TLS");
                    done.add("the TLS files of " + want.get("ssl-cert") + " (it had " + had.get("ssl-cert") + ")");
                } catch (SQLException e) {
                    try {
                        set(c, had);
                        st.execute("ALTER INSTANCE RELOAD TLS");
                    } catch (SQLException ignored) {
                        // the TLS it had stays: RELOAD TLS keeps it when it fails
                    }
                    return "NOT applied: MySQL refused the TLS files of " + want.get("ssl-cert") + " (" + e.getMessage()
                            + "), it keeps " + had.get("ssl-cert") + " until its next start";
                }
            }
            if (wantSecure != hadSecure) {
                st.execute("SET GLOBAL require_secure_transport = " + (wantSecure ? "ON" : "OFF"));
                done.add("require_secure_transport " + (wantSecure ? "ON" : "OFF"));
            }
            return "the running MySQL given " + String.join(" and ", done) + ", without a restart";
        }
    }

    /**
     * At every start (RootPartStart, after MysqlSslDir, before MysqlCrl), as root: my.cnf and the panel's TLS
     * configuration made readable by mysqld (an enabled MySQL that could not start on my.cnf started), the installation's
     * TLS lines moved from my.cnf to the panel's own file ({@link #ownFile}), and the running MySQL given what the TLS file names. Nothing of TLS when the panel has not configured it, or MySQL does not run
     * (it reads the file at its start).
     */
    public static void ensureAtBoot() {
        try {
            // my.cnf first: the panel's settings page restored it root's alone until 05/12/2026,
            // and FreeBSD's rc script gives it to mysqld with --defaults-extra-file: mysqld, as mysql,
            // refuses to start on it ("Failed to open required defaults file", measured on the VM). A MySQL that is
            // enabled and down is started again now that it can; one that runs read it at its start.
            Path cnf = MysqlSocket.myCnf();
            String cnfMade = cnf == null ? null : readable(cnf);
            if (cnfMade != null) {
                LOGGER.info("[MysqlTlsConf] DONE: " + cnfMade);
                if (!Shell.run(STATUS, "service", "mysql-server", "status").success()
                        && Shell.run(STATUS, "service", "mysql-server", "enabled").success()) {
                    if (Shell.run(START, "service", "mysql-server", "start").success()
                            && Shell.run(STATUS, "service", "mysql-server", "status").success())
                        LOGGER.info("[MysqlTlsConf] DONE: MySQL started, it could not start on " + cnf + " root's alone");
                    else LOGGER.warning("[MysqlTlsConf] MySQL is enabled and down, and did not start with " + cnf + " readable: see its error log");
                }
            }
            String moved = ownFile();
            if (moved != null) LOGGER.info("[MysqlTlsConf] DONE: " + moved);
            Path conf = MysqlCrl.conf();
            if (conf == null) return;
            String made = readable(conf);
            if (made != null) LOGGER.info("[MysqlTlsConf] DONE: " + made);
            if (!PackageServices.runsOrStarts("mysql-server")) return;
            Map<String, String> want = settings(FileText.read(conf));
            String root = org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword();
            org.daemoxcp.web.db.MysqlLocal.ready(root);
            try (Connection c = org.daemoxcp.web.db.MysqlLocal.connect("root", root, "mysql", 5000)) {
                String r = applyRunning(c, want);
                if (r == null) return;
                if (r.startsWith("NOT")) LOGGER.warning("[MysqlTlsConf] " + r);
                else LOGGER.info("[MysqlTlsConf] DONE: " + r);
            }
        } catch (Throwable t) {
            org.daemoxcp.web.db.MysqlLocal.notDone(LOGGER, "[MysqlTlsConf] not checked at this start", t);
        }
    }
}
