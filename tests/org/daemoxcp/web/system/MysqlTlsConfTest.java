package org.daemoxcp.web.system;

import org.daemoxcp.web.util.Shell;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.stream.Stream;

/**
 * MySQL's TLS configuration readable by mysqld (MysqlTlsConf; closing round of the security review, 05/12/2026). The
 * TLS page wrote conf.d/panel-ssl.cnf with Files.writeString: a new one took the panel's umask (077) and was root's
 * alone, mysqld (which reads its option files as mysql) skipped the whole !includedir and started with certificates of
 * its own, which no client checking the panel's CA accepts. Found on the VM by the closing browser round.
 *
 *  1. written from a JVM with umask 077, the panel's: a new file and a file that was root's alone both rw-r--r--,
 *     root's, read by the mysql user; the folders made for it rwxr-xr-x; Files.writeString, the old way, in the same
 *     JVM, gives a file mysql cannot read (the control); my.cnf from the MySQL settings page: a new one rw-r--r--, one
 *     that was there keeps its rights; a backup restored (MysqlConfigChange.write, then readable) in place and readable, where Files.copy, the
 *     restore until 05/12/2026, gave my.cnf 0600 (the control);
 *  2. the repair at every start: root's file without read for mysqld made rw-r--r--; one already readable (by all, or
 *     by the group mysql), a link, a file of another owner left as they are;
 *  3. what of TLS the file names, as mysqld reads it ([mysqld] only, - and _ alike, comments skipped);
 *  4. in the sources: the TLS page writes the file only through MysqlTlsConf.write, the settings page my.cnf only
 *     through writeMyCnf and restores it only through MysqlConfigChange, and every start repairs them after MysqlSslDir and
 *     before MysqlCrl;
 *  5. the real MySQL of the VM (-Dpanel.secrets= or PANEL_SECRETS= the panel's secrets file): the state found on the VM made again (the
 *     file root's alone, MySQL restarted: its own certificate on 3306), then the start's repair: the file readable, the
 *     panel's certificate served without a restart (the same mysqld), and after a restart too; files MySQL refuses are
 *     not applied and the TLS it had stays; nothing to do the second time. Then my.cnf root's alone and MySQL restarted
 *     on it, as a restore did until 05/12/2026: it does not start ("Failed to open required defaults file", the
 *     control); the start's repair makes my.cnf readable and starts it; a real restore and a
 *     restart leave it running.
 *
 * On the VM, as root, from the project's folder (it reads src/ and starts su, openssl and service). Part 5 restarts
 * MySQL four times and leaves it running, serving the panel's certificate, both files readable:
 *   PANEL_SECRETS=/home/panel/config/panel-secrets.properties java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.MysqlTlsConfTest
 */
public class MysqlTlsConfTest {

    private static int failures = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failures++;
    }

    static String mode(Path p) throws Exception {
        return PosixFilePermissions.toString(Files.getPosixFilePermissions(p, LinkOption.NOFOLLOW_LINKS));
    }

    static String owner(Path p) throws Exception {
        return Files.getOwner(p, LinkOption.NOFOLLOW_LINKS).getName();
    }

    /** What the mysql user reads of the file ("" when it cannot). */
    static String asMysql(Path p) {
        Shell.Result r = Shell.run(Duration.ofSeconds(20), "/usr/bin/su", "-m", "mysql", "-c", "/bin/cat " + p);
        return r.success() ? r.output() : "";
    }

    public static void main(String[] args) throws Exception {
        if (!"root".equals(System.getProperty("user.name"))) {
            System.out.println("needs root (on the VM): it reads files as the mysql user and restarts MySQL");
            System.exit(1);
        }
        if (args.length == 0) {
            // This JVM's umask is whoever started it (the suite: 022). The checks run in one started with 077, the
            // panel's: there a file Java makes without rights of its own is root's alone.
            String java = System.getProperty("java.home") + "/bin/java";
            String secrets = secrets();
            Shell.Result r = Shell.runPanelPart(Duration.ofMinutes(10), Map.of(), "/bin/sh", "-c", "umask 077 && exec \"$0\" \"$@\"", java,
                    "-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"), "-Dpanel.secrets=" + (secrets == null ? "" : secrets),
                    "-cp", System.getProperty("java.class.path"), MysqlTlsConfTest.class.getName(), "--inside");
            System.out.print(r.output());
            boolean ran = r.output().contains("== 4. In the sources ==");
            if (!ran) System.out.println("  FAILED the checks did not run in a JVM with umask 077 (exit " + r.exitCode() + ")");
            System.exit(ran && r.exitCode() == 0 && r.output().contains("\nALL OK") ? 0 : 1);
        }

        // A folder the mysql user can enter, of a name nobody can make first (never a fixed name in a shared folder).
        Path work = Files.createTempDirectory(Path.of("/var/tmp"), "tlsconf.");
        Files.setPosixFilePermissions(work, PosixFilePermissions.fromString("rwxr-xr-x"));
        try {
            written(work);
            repair(work);
            settings();
            sources();
            realMysql();
        } finally {
            try (Stream<Path> all = Files.walk(work)) {
                for (Path p : all.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
            }
        }
        System.out.println(failures == 0 ? "\nALL OK" : "\n" + failures + " CHECKS FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    static void written(Path work) throws Exception {
        System.out.println("\n== 1. Written from a JVM with umask 077 (the panel's) ==");
        Path control = work.resolve("control.cnf");
        Files.writeString(control, "[mysqld]\n", StandardCharsets.UTF_8);
        check("the control: Files.writeString here gives " + mode(control) + ", which mysql cannot read",
                mode(control).equals("rw-------") && asMysql(control).isEmpty());

        String text = "[mysqld]\nssl-ca=/x/ca-cert.pem\nssl-cert=/x/server-cert.pem\nssl-key=/x/server-key.pem\nrequire_secure_transport=ON\n";
        Path made = work.resolve("etc/mysql/conf.d/panel-ssl.cnf");
        MysqlTlsConf.write(made, text);
        check("a new file in folders that were missing: " + mode(made) + " " + owner(made) + ", the text as given",
                mode(made).equals("rw-r--r--") && owner(made).equals("root") && Files.readString(made).equals(text));
        check("  the folders made for it rwxr-xr-x (" + mode(work.resolve("etc")) + " " + mode(work.resolve("etc/mysql"))
                + " " + mode(work.resolve("etc/mysql/conf.d")) + ")", mode(work.resolve("etc")).equals("rwxr-xr-x")
                && mode(work.resolve("etc/mysql")).equals("rwxr-xr-x") && mode(work.resolve("etc/mysql/conf.d")).equals("rwxr-xr-x"));
        check("  the mysql user reads it", asMysql(made).equals(text));

        Files.setPosixFilePermissions(made, PosixFilePermissions.fromString("rw-------"));
        Object before = Files.readAttributes(made, java.nio.file.attribute.BasicFileAttributes.class).fileKey();
        MysqlTlsConf.write(made, text.replace("ON", "OFF"));
        check("over a file root's alone (as the TLS page left it until today): " + mode(made) + ", in one step (a new file: "
                + !before.equals(Files.readAttributes(made, java.nio.file.attribute.BasicFileAttributes.class).fileKey()) + "), read by mysql",
                mode(made).equals("rw-r--r--") && asMysql(made).contains("require_secure_transport=OFF"));
        try (Stream<Path> left = Files.list(made.getParent())) {
            check("  no copy left next to it", left.count() == 1);
        }

        Path myCnf = work.resolve("my.cnf");
        org.daemoxcp.web.handlers.mysql.MysqlConfigApi.writeMyCnf(myCnf, "[mysqld]\nport = 3306\n");
        check("my.cnf from the MySQL settings page, new: " + mode(myCnf) + ", read by mysql",
                mode(myCnf).equals("rw-r--r--") && asMysql(myCnf).contains("port = 3306"));
        Files.setPosixFilePermissions(myCnf, PosixFilePermissions.fromString("rw-r-----"));
        org.daemoxcp.web.handlers.mysql.MysqlConfigApi.writeMyCnf(myCnf, "[mysqld]\nport = 3307\n");
        check("  one that was there keeps its rights (" + mode(myCnf) + ")", mode(myCnf).equals("rw-r-----")
                && Files.readString(myCnf).contains("3307"));

        // A backup restored from the settings page. Its backups are made here too (createBackup: Files.copy).
        Path live = work.resolve("restore/my.cnf"), backup = work.resolve("restore/my.cnf.20261205_090000.bak");
        MysqlTlsConf.write(live, "[mysqld]\nport = 3306\n");
        Files.copy(live, backup);
        Files.writeString(live, "[mysqld]\nport = 3399\n");
        Path old = work.resolve("restore/old.cnf");
        MysqlTlsConf.write(old, "[mysqld]\n");
        Files.copy(backup, old, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        check("the control: a backup made here is " + mode(backup) + ", and Files.copy of it over my.cnf (the restore until today) gives "
                + mode(old) + ", which mysql cannot read", mode(backup).equals("rw-------") && mode(old).equals("rw-------") && asMysql(old).isEmpty());
        Object inode = Files.readAttributes(live, java.nio.file.attribute.BasicFileAttributes.class).fileKey();
        MysqlConfigChange.write(live, Files.readAllBytes(backup));
        String said = MysqlTlsConf.readable(live);
        check("my.cnf restored from a backup: " + mode(live) + ", the backup's text, in one move (another file by the same name, nothing left beside it), read by mysql, nothing said (" + said + ")",
                mode(live).equals("rw-r--r--") && Files.readString(live).equals("[mysqld]\nport = 3306\n")
                && !inode.equals(Files.readAttributes(live, java.nio.file.attribute.BasicFileAttributes.class).fileKey())
                && java.util.Set.of(live.getParent().toFile().list()).equals(java.util.Set.of("my.cnf", "my.cnf.20261205_090000.bak", "old.cnf"))
                && asMysql(live).contains("port = 3306") && said == null);
        Files.setPosixFilePermissions(live, PosixFilePermissions.fromString("rw-------"));
        MysqlConfigChange.write(live, Files.readAllBytes(backup));
        said = MysqlTlsConf.readable(live);
        check("  one root's alone (as a restore left it until today) made readable, and said: " + mode(live) + " (" + said + ")",
                mode(live).equals("rw-r--r--") && said != null && said.contains("rw-------"));
    }

    static void repair(Path work) throws Exception {
        System.out.println("\n== 2. The repair at every start ==");
        Path closed = work.resolve("closed.cnf");
        Files.writeString(closed, "[mysqld]\n");
        Files.setPosixFilePermissions(closed, PosixFilePermissions.fromString("rw-------"));
        String done = MysqlTlsConf.readable(closed);
        check("root's file without read for mysqld: " + mode(closed) + ", said (" + done + ")",
                mode(closed).equals("rw-r--r--") && done != null && done.contains("rw------- -> rw-r--r--") && !asMysql(closed).isEmpty());
        check("  the second time nothing to do", MysqlTlsConf.readable(closed) == null);

        Path group = work.resolve("group.cnf");
        Files.writeString(group, "[mysqld]\n");
        Files.setPosixFilePermissions(group, PosixFilePermissions.fromString("rw-r-----"));
        Shell.run(Duration.ofSeconds(10), "/usr/sbin/chown", "root:mysql", group.toString());
        check("root:mysql rw-r----- (mysqld reads it through its group): left as it is",
                MysqlTlsConf.readable(group) == null && mode(group).equals("rw-r-----"));

        Path target = work.resolve("target.cnf"), link = work.resolve("link.cnf");
        Files.writeString(target, "[mysqld]\n");
        Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rw-------"));
        Files.createSymbolicLink(link, target);
        check("a link: left as it is, the file behind it too (" + mode(target) + ")",
                MysqlTlsConf.readable(link) == null && mode(target).equals("rw-------"));

        Path others = work.resolve("others.cnf");
        Files.writeString(others, "[mysqld]\n");
        Files.setPosixFilePermissions(others, PosixFilePermissions.fromString("rw-------"));
        Shell.run(Duration.ofSeconds(10), "/usr/sbin/chown", "nobody", others.toString());
        check("a file of another owner (nobody): left as it is (" + owner(others) + " " + mode(others) + ")",
                MysqlTlsConf.readable(others) == null && mode(others).equals("rw-------"));
        check("a file that is not there: nothing", MysqlTlsConf.readable(work.resolve("none.cnf")) == null);
    }

    static void settings() {
        System.out.println("\n== 3. What of TLS the file names ==");
        Map<String, String> s = MysqlTlsConf.settings("[client]\nssl-ca=/client/ca.pem\n[mysqld]\n# ssl-key=/commented.pem\n"
                + "ssl_ca = /a/ca.pem\nssl-cert=/a/server-cert.pem\nssl-key=/a/server-key.pem\nssl-crl=/a/ca-crl.pem\n"
                + "require_secure_transport=ON\nport=3306\n[mysqldump]\nssl-cert=/dump.pem\n");
        check("[mysqld] only, _ and - alike, comments skipped: " + s, s.equals(Map.of("ssl-ca", "/a/ca.pem",
                "ssl-cert", "/a/server-cert.pem", "ssl-key", "/a/server-key.pem", "ssl-crl", "/a/ca-crl.pem",
                "require-secure-transport", "ON")));
        check("ON, 1 and TRUE are on; OFF, 0 and none are not", MysqlTlsConf.on("ON") && MysqlTlsConf.on("1") && MysqlTlsConf.on("true")
                && !MysqlTlsConf.on("OFF") && !MysqlTlsConf.on("0") && !MysqlTlsConf.on(null));
    }

    static void sources() throws Exception {
        System.out.println("\n== 4. In the sources ==");
        String tls = Files.readString(Path.of("src/main/java/org/daemoxcp/web/handlers/mysql/MysqlTlsActions.java"));
        int at = tls.indexOf("static Applied configureMysqlSsl(");
        String configure = tls.substring(at, tls.indexOf("\n    }\n", at));
        check("the TLS page writes panel-ssl.cnf only through MysqlTlsConf.write",
                configure.contains("MysqlTlsConf.write(confPath, confContent)") && !configure.contains("writeString(java.nio.file.Path.of(confPath)")
                && !configure.contains("mkdirs()"));
        String settings = Files.readString(Path.of("src/main/java/org/daemoxcp/web/handlers/mysql/MysqlConfigApi.java"));
        long direct = settings.lines().filter(l -> l.contains("Files.writeString(") || l.contains("Files.write(")).count();
        check("the MySQL settings page writes my.cnf only through writeMyCnf, and that in one move (" + direct + " Files.write)",
                direct == 0 && Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/MysqlConfigChange.java")).contains("AtomicReplace.bytesKeepingRights(real, content,")
                && settings.contains("MysqlConfigChange.write(file, content)") && settings.contains("public static void writeMyCnf(Path file, String content)"));
        int restore = settings.indexOf("private void restoreBackup(");
        String restoreBody = settings.substring(restore, settings.indexOf("\n    }\n", restore));
        check("  a backup restored through MysqlConfigChange and made readable, never copied over my.cnf",
                restoreBody.contains("MysqlConfigChange.apply(Paths.get(myCnfPath), Files.readAllBytes(backupPath)")
                && restoreBody.contains("MysqlTlsConf.readable(Paths.get(myCnfPath))") && !restoreBody.contains("Files.copy("));
        String start = Files.readString(Path.of("src/main/java/org/daemoxcp/web/RootPartStart.java"));
        int dir = start.indexOf("MysqlSslDir.ensureAtBoot();"), conf = start.indexOf("MysqlTlsConf.ensureAtBoot();"),
                crl = start.indexOf("MysqlCrl.ensureAtBoot();");
        check("every start repairs it, after MysqlSslDir and before MysqlCrl", dir > 0 && conf > dir && crl > conf);
    }

    /** The certificate MySQL serves on 3306, by its SHA-256 (openssl's STARTTLS for MySQL). */
    static String served() {
        Shell.Result r = Shell.run(Duration.ofSeconds(30), "/bin/sh", "-c",
                "echo | /usr/bin/openssl s_client -starttls mysql -connect 127.0.0.1:3306 2>/dev/null"
                        + " | /usr/bin/openssl x509 -noout -fingerprint -sha256 -subject 2>/dev/null");
        return r.outputTrim();
    }

    static String fingerprint(Path cert) {
        return Shell.run(Duration.ofSeconds(20), "/usr/bin/openssl", "x509", "-noout", "-fingerprint", "-sha256", "-in", cert.toString())
                .outputTrim();
    }

    static String mysqldPid() {
        return Shell.run(Duration.ofSeconds(10), "/bin/sh", "-c", "/bin/pgrep -x mysqld").outputTrim();
    }

    static boolean restartMysql() throws Exception {
        boolean ok = Shell.run(Duration.ofMinutes(3), "service", "mysql-server", "restart").success();
        for (int i = 0; i < 60 && !served().contains("Fingerprint"); i++) Thread.sleep(500);
        return ok;
    }

    static String one(Connection c, String sql) throws Exception {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    /** The panel's secrets file: -Dpanel.secrets= (the kit's JOPTS) or PANEL_SECRETS=. */
    static String secrets() {
        String s = System.getProperty("panel.secrets");
        return s != null && !s.isEmpty() ? s : System.getenv("PANEL_SECRETS");
    }

    static void realMysql() throws Exception {
        System.out.println("\n== 5. The real MySQL of the VM ==");
        String secrets = secrets();
        if (secrets == null || secrets.isEmpty()) {
            System.out.println("  (no PANEL_SECRETS: the real MySQL is checked on the VM)");
            return;
        }
        Path conf = MysqlCrl.conf();
        if (conf == null) {
            check("the panel has configured MySQL's TLS on this server (conf.d/panel-ssl.cnf)", false);
            return;
        }
        Properties p = new Properties();
        try (InputStream in = Files.newInputStream(Path.of(secrets))) { p.load(in); }
        String pw = p.getProperty(org.daemoxcp.web.security.PanelSecrets.MYSQL_ROOT_PASSWORD, "");
        // The start reads root's password where the panel keeps it: the folder of the file given.
        var dir = org.daemoxcp.web.security.PanelSecrets.class.getDeclaredField("dir");
        dir.setAccessible(true);
        dir.set(null, Path.of(secrets).toAbsolutePath().getParent());
        Map<String, String> want = MysqlTlsConf.settings(Files.readString(conf));
        String panelCert = fingerprint(Path.of(want.get("ssl-cert")));
        System.out.println("  the file: " + conf + " " + mode(conf) + "; the panel's certificate " + panelCert);

        // The state found on the VM: the file root's alone, MySQL started after it.
        Files.setPosixFilePermissions(conf, PosixFilePermissions.fromString("rw-------"));
        check("the state found on the VM made again: the file root's alone, MySQL restarted", restartMysql());
        String own = served();
        check("  the control: MySQL serves a certificate of its own, not the panel's (" + own.replaceAll("\\s+", " ") + ")",
                own.contains("Fingerprint") && !own.contains(panelCert.replaceAll(".*=", "")));

        String pid = mysqldPid();
        MysqlTlsConf.ensureAtBoot();
        String now = served();
        check("the start's repair: the file " + mode(conf) + ", read by mysql", mode(conf).equals("rw-r--r--") && !asMysql(conf).isEmpty());
        check("  the panel's certificate served at once (" + now.replaceAll("\\s+", " ") + ")", now.contains(panelCert.replaceAll(".*=", "")));
        check("  without a restart: the same mysqld (" + pid + " -> " + mysqldPid() + ")", !pid.isEmpty() && pid.equals(mysqldPid()));
        try (Connection c = org.daemoxcp.web.db.MysqlLocal.root(pw, "mysql")) {
            check("  require_secure_transport as the file says (" + want.get("require-secure-transport") + ": "
                    + one(c, "SELECT @@GLOBAL.require_secure_transport") + ")",
                    MysqlTlsConf.on(want.get("require-secure-transport")) == "1".equals(one(c, "SELECT @@GLOBAL.require_secure_transport")));
            check("  nothing to do the second time", MysqlTlsConf.applyRunning(c, want) == null);

            Map<String, String> bad = new LinkedHashMap<>(want);
            bad.put("ssl-ca", "/nonexistent/ca-cert.pem");
            bad.put("ssl-cert", "/nonexistent/server-cert.pem");
            bad.put("ssl-key", "/nonexistent/server-key.pem");
            String refused = MysqlTlsConf.applyRunning(c, bad);
            check("files MySQL refuses: not applied (" + refused + ")", refused != null && refused.startsWith("NOT applied"));
            check("  the files it had put back (" + one(c, "SELECT @@GLOBAL.ssl_cert") + "), the panel's certificate still served",
                    want.get("ssl-cert").equals(one(c, "SELECT @@GLOBAL.ssl_cert")) && served().contains(panelCert.replaceAll(".*=", "")));
        }
        check("MySQL restarted once more", restartMysql());
        check("  the panel's certificate from its start: the file is read now", served().contains(panelCert.replaceAll(".*=", "")));
        try (Connection c = org.daemoxcp.web.db.MysqlLocal.root(pw, "mysql")) {
            check("  and the start has nothing to do", MysqlTlsConf.applyRunning(c, want) == null);
        }
        myCnf(panelCert.replaceAll(".*=", ""));
    }

    static boolean mysqlRunning() {
        return Shell.run(Duration.ofSeconds(15), "service", "mysql-server", "status").success();
    }

    /**
     * my.cnf root's alone, as a restore from the settings page left it until 05/12/2026, and MySQL restarted on it, as
     * the restore did: it does not start. The start's repair, then a real restore. MySQL's own
     * error log of that failed start (mysqld_safe's, in its data folder) removed if it was not there before.
     */
    static void myCnf(String panelFingerprint) throws Exception {
        Path cnf = MysqlSocket.myCnf();
        if (cnf == null) {
            check("MySQL's my.cnf is here", false);
            return;
        }
        String cnfMode = mode(cnf);
        Path err = Path.of("/var/db/mysql", Shell.run(Duration.ofSeconds(5), "/bin/hostname").outputTrim() + ".err");
        boolean errBefore = Files.exists(err, java.nio.file.LinkOption.NOFOLLOW_LINKS);
        Path work = Files.createTempDirectory(Path.of("/var/tmp"), "tlsconf-cnf.");
        try {
            Files.setPosixFilePermissions(cnf, PosixFilePermissions.fromString("rw-------"));
            Shell.run(Duration.ofMinutes(3), "service", "mysql-server", "restart");
            String why = Files.exists(err) ? Files.readString(err) : "";
            check("the control: my.cnf root's alone, MySQL restarted on it: it does not start ("
                    + (why.contains("Failed to open required defaults file") ? "Failed to open required defaults file" : "no such line") + ")",
                    !mysqlRunning() && why.contains("Failed to open required defaults file"));
            MysqlTlsConf.ensureAtBoot();
            String now = served();
            for (int i = 0; i < 60 && !now.contains("Fingerprint"); i++) { Thread.sleep(500); now = served(); }
            check("the start's repair: my.cnf " + mode(cnf) + ", MySQL started again, the panel's certificate served",
                    mode(cnf).equals("rw-r--r--") && mysqlRunning() && now.contains(panelFingerprint));
            check("  the next start: nothing to do (" + MysqlTlsConf.readable(cnf) + ")", MysqlTlsConf.readable(cnf) == null);

            // A real restore, as the settings page does it: the backup made under the panel's umask, then written over
            // my.cnf and MySQL restarted.
            Path backup = work.resolve("my.cnf.20261205_100000.bak");
            Files.copy(cnf, backup);
            MysqlConfigChange.write(cnf, Files.readAllBytes(backup));
            String said = MysqlTlsConf.readable(cnf);
            check("a backup (" + mode(backup) + ") restored over my.cnf: " + mode(cnf) + ", nothing to say (" + said + "), MySQL restarted on it",
                    mode(backup).equals("rw-------") && mode(cnf).equals("rw-r--r--") && said == null && restartMysql() && mysqlRunning()
                    && served().contains(panelFingerprint));
        } finally {
            if (!mode(cnf).equals(cnfMode)) Files.setPosixFilePermissions(cnf, PosixFilePermissions.fromString(cnfMode));
            if (!mysqlRunning()) Shell.run(Duration.ofMinutes(3), "service", "mysql-server", "start");
            if (!errBefore) Files.deleteIfExists(err);
            Shell.run(Duration.ofSeconds(10), "rm", "-rf", work.toString());
        }
        check("MySQL left running, my.cnf " + mode(cnf), mysqlRunning());
    }
}
