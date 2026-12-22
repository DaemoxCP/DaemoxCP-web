package org.daemoxcp.web.handlers.system;

import org.daemoxcp.web.Main;
import org.daemoxcp.web.db.DatabaseManager;
import org.daemoxcp.web.i18n.I18n;

import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.concurrent.Callable;

/**
 * Where MySQL's data and its error log are, for what root does with them in the move to 8.4 and back (security review
 * 01/12/2026, F44, F71). Until then both came from any line of my.cnf, in any group of it, which an administrator
 * (services.manage) writes from the MySQL page: {@code [panel-notes] datadir=/etc} made the way back to 8.0 move /etc
 * aside as root and give it to mysql, and {@code log_error=/etc/master.passwd} put its last lines in the job's log.
 *
 * <ol>
 *   <li>my.cnf as mysqld reads it: only [mysqld], [server], [mysqld-8.0], [mysqld-8.4]; loose-, - and _, quotes,
 *       comments, the last line winning.</li>
 *   <li>The data folder: only MySQL's under /var/db, the same as MySQL's own and as the copy's.</li>
 *   <li>The error log: only in /var/log/mysql or in the data folder.</li>
 *   <li>On the VM, as root: the tail of the log read as mysql (a file only root reads gives nothing, a link too), the
 *       data folder a real folder of mysql's, and MySQL's own @@datadir the same as my.cnf's.</li>
 *   <li>The sources: the rollback and the upgrade use the checks, the copy records its folder.</li>
 * </ol>
 *
 * Run it as root on the VM from an empty directory with "database/" inside, src/ linked (crltw-secrets.zsh does it):
 *   PANEL_SECRETS=/home/panel/config/panel-secrets.properties java -cp tests:daemoxcp-web.jar org.daemoxcp.web.handlers.system.MysqlDataDirTest
 */
public class MysqlDataDirTest {

    static int failures = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failures++;
    }

    /** The message of the IllegalStateException it throws, null if it does not. */
    static String refusal(Callable<?> c) {
        try {
            c.call();
            return null;
        } catch (IllegalStateException e) {
            return e.getMessage();
        } catch (Exception e) {
            return "other: " + e;
        }
    }

    public static void main(String[] args) throws Exception {
        I18n.setCurrent("en");
        options();
        dataDir();
        errorLog();
        onTheVm();
        sources();
        System.out.println(failures == 0 ? "\nALL OK" : "\n" + failures + " CHECKS FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    static void options() {
        System.out.println("== 1. my.cnf as mysqld reads it ==");
        String cnf = "[client]\ndatadir = /client\n[mysqld]\n# datadir = /comment\nport = 3306\ndatadir = /first\n"
                + "[panel-notes]\ndatadir=/etc\nlog_error=/etc/master.passwd\n[mysqldump]\ndatadir=/dump\n";
        check("[mysqld] only: /first, not [client], [panel-notes] nor [mysqldump]: " + SystemMysql84.serverOption(cnf, "datadir"),
                "/first".equals(SystemMysql84.serverOption(cnf, "datadir")));
        check("  log_error under another group: none", "".equals(SystemMysql84.serverOption(cnf, "log_error")));
        check("  before any group: not mysqld's", "".equals(SystemMysql84.serverOption("datadir=/x\n[client]\n", "datadir")));
        check("the last one wins, [server] and [mysqld-8.4] read too",
                "/c".equals(SystemMysql84.serverOption("[mysqld]\ndatadir=/a\n[server]\ndatadir=/b\n[mysqld-8.4]\ndatadir=/c\n", "datadir")));
        check("  [mysqld-8.0] too, groups in any case of letters and with spaces",
                "/d".equals(SystemMysql84.serverOption("[ MySQLd-8.0 ]\ndatadir=/d\n", "datadir")));
        check("- and _ the same, the loose- prefix: log-error, loose_log_error",
                "/l2".equals(SystemMysql84.serverOption("[mysqld]\nlog-error=/l1\nloose_log_error=/l2\n", "log_error"))
                        && "/l1".equals(SystemMysql84.serverOption("[mysqld]\nlog-error=/l1\n", "log_error")));
        check("quotes removed, a comment after the value too",
                "/q".equals(SystemMysql84.serverOption("[mysqld]\ndatadir = \"/q\"\n", "datadir"))
                        && "/r".equals(SystemMysql84.serverOption("[mysqld]\ndatadir = /r   # the data\n", "datadir")));
        check("another option that starts the same: not it", "".equals(SystemMysql84.serverOption("[mysqld]\ndatadirx=/x\n", "datadir")));
    }

    static void dataDir() {
        System.out.println("\n== 2. The data folder ==");
        check("none in my.cnf: /var/db/mysql", "/var/db/mysql".equals(SystemMysql84.dataDirOf("[mysqld]\nport=3306\n")));
        check("  /var/db/mysql/ (the slash): /var/db/mysql", "/var/db/mysql".equals(SystemMysql84.dataDirOf("[mysqld]\ndatadir=/var/db/mysql/\n")));
        check("  /var/db/mysql84: accepted", "/var/db/mysql84".equals(SystemMysql84.dataDirOf("[mysqld]\ndatadir=/var/db/mysql84\n")));
        check("  /etc under a group mysqld never reads: the default, not /etc",
                "/var/db/mysql".equals(SystemMysql84.dataDirOf("[mysqld]\nport=3306\n[panel-notes]\ndatadir=/etc\n")));
        for (String bad : new String[]{"/etc", "/root/.ssh", "/usr/local/etc/rc.d", "/var/db/pkg", "/var/db/mysql/../../etc",
                "/var/db/mysqlx/inside", "/var/db", "relative/mysql", "/var/db/mysql x"}) {
            String r = refusal(() -> SystemMysql84.dataDirOf("[mysqld]\ndatadir=" + bad + "\n"));
            check("refused: " + bad, r != null && r.contains("/var/db/mysql") && !r.startsWith("other"));
        }
        check("MySQL's own folder the same: accepted", "/var/db/mysql".equals(SystemMysql84.sameDataDir("/var/db/mysql", "/var/db/mysql")));
        check("  MySQL not answering: my.cnf's", "/var/db/mysql".equals(SystemMysql84.sameDataDir("/var/db/mysql", "")));
        String r = refusal(() -> SystemMysql84.sameDataDir("/var/db/mysql", "/var/db/mysql84"));
        check("  another one (rc.conf's mysql_dbdir): refused, with both: " + r, r != null && r.contains("/var/db/mysql84"));
        check("the copy recorded the same folder: it", "/var/db/mysql".equals(SystemMysql84.recordedDataDir("/var/db/mysql", "/var/db/mysql/")));
        check("  a copy made before 05/12/2026 (none recorded): the checked one", "/var/db/mysql".equals(SystemMysql84.recordedDataDir("/var/db/mysql", "")));
        r = refusal(() -> SystemMysql84.recordedDataDir("/var/db/mysql84", "/var/db/mysql"));
        check("  another one: refused, not put back elsewhere: " + r, r != null && r.contains("/var/db/mysql84"));
        r = refusal(() -> SystemMysql84.recordedDataDir("/var/db/mysql", "/etc"));
        check("  a recorded folder that is not MySQL's: refused", r != null && !r.startsWith("other"));
    }

    static void errorLog() {
        System.out.println("\n== 3. The error log ==");
        String d = "/var/db/mysql";
        check("the installation's /var/log/mysql/error.log", "/var/log/mysql/error.log".equals(SystemMysql84.errorLogOf("[mysqld]\nlog_error = /var/log/mysql/error.log\n", d)));
        check("  a name alone: in the data folder, as mysqld reads it", "/var/db/mysql/host.err".equals(SystemMysql84.errorLogOf("[mysqld]\nlog-error=host.err\n", d)));
        check("  in the data folder", "/var/db/mysql/x/e.log".equals(SystemMysql84.errorLogOf("[mysqld]\nlog_error=/var/db/mysql/x/e.log\n", d)));
        for (String bad : new String[]{"/etc/master.passwd", "/home/panel/config/panel-secrets.properties", "/var/log/mysql/../../etc/master.passwd",
                "/var/log/mysql", "/var/log/mysql/", "/var/log/mysqlx/e.log", "/var/db/mysql84/e.log", "../etc/passwd"})
            check("not read: " + bad + " (" + SystemMysql84.errorLogOf("[mysqld]\nlog_error=" + bad + "\n", d) + ")",
                    SystemMysql84.errorLogOf("[mysqld]\nlog_error=" + bad + "\n", d) == null);
        check("  /etc/master.passwd under [panel-notes]: not read", SystemMysql84.errorLogOf("[mysqld]\n[panel-notes]\nlog_error=/etc/master.passwd\n", d) == null);
        check("  none: null (then mysqld's default, <data folder>/<host>.err)", SystemMysql84.errorLogOf("[mysqld]\n", d) == null);
    }

    static void onTheVm() throws Exception {
        System.out.println("\n== 4. On the VM ==");
        if (!"root".equals(System.getProperty("user.name")) || !Files.isDirectory(Path.of("/var/db/mysql"))) {
            System.out.println("  (not root on a server with MySQL: checked on the VM)");
            return;
        }
        Path t = Files.createTempDirectory(Path.of("/var/tmp"), "mdd.");
        try {
            Files.setPosixFilePermissions(t, PosixFilePermissions.fromString("rwx--x--x"));
            Path rootOnly = t.resolve("root-only"), mysqls = t.resolve("mysqls"), link = t.resolve("link");
            Files.writeString(rootOnly, "one\ntwo\nSECRET-ROOT-LINE\n");
            Files.setPosixFilePermissions(rootOnly, PosixFilePermissions.fromString("rw-------"));
            Files.writeString(mysqls, "a\nb\nc\nd\nLAST-MYSQL-LINE\n");
            Files.setPosixFilePermissions(mysqls, PosixFilePermissions.fromString("rw-------"));
            Files.setOwner(mysqls, t.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName("mysql"));
            Files.createSymbolicLink(link, rootOnly);
            String tail = SystemMysql84.errorLogTail(mysqls.toString());
            check("a log only mysql reads: its last three lines: " + tail.replace("\n", " | "),
                    tail.equals("c\nd\nLAST-MYSQL-LINE"));
            check("  a file only root reads: nothing (read as mysql, not as root)", !SystemMysql84.errorLogTail(rootOnly.toString()).contains("SECRET"));
            check("  a link to it: nothing either", !SystemMysql84.errorLogTail(link.toString()).contains("SECRET"));
            check("  a path the shell would read: not run", SystemMysql84.errorLogTail("/var/log/mysql/x;id").isEmpty());

            check("/var/db/mysql: a folder of mysql's", SystemMysql84.dataDirIsMysqls("/var/db/mysql"));
            Path toData = t.resolve("data-link");
            Files.createSymbolicLink(toData, Path.of("/var/db/mysql"));
            check("  a link to it: not", !SystemMysql84.dataDirIsMysqls(toData.toString()));
            check("  /etc, root's: not", !SystemMysql84.dataDirIsMysqls("/etc"));
            check("  a folder that is not there: not", !SystemMysql84.dataDirIsMysqls("/var/db/mysql-not-there"));
        } finally {
            try (var s = Files.walk(t)) {
                s.sorted(java.util.Comparator.reverseOrder()).forEach(p -> { try { Files.delete(p); } catch (Exception ignored) { } });
            }
        }

        String secrets = System.getenv("PANEL_SECRETS");
        if (secrets == null || secrets.isEmpty()) {
            System.out.println("  (no PANEL_SECRETS: MySQL's own data folder is checked with it)");
            return;
        }
        Path config = Path.of("config");
        Files.createDirectories(config, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Files.copy(Path.of(secrets), config.resolve("panel-secrets.properties"), StandardCopyOption.REPLACE_EXISTING);
        Files.setPosixFilePermissions(config.resolve("panel-secrets.properties"), PosixFilePermissions.fromString("rw-------"));
        PrintStream out = System.out;
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        Main.dbManager = new DatabaseManager();
        if (Main.dbManager.check_tables() < 2) { Main.dbManager.create_tables(); Main.dbManager.insert_data_default(); }
        System.setOut(out);
        String server = SystemMysql84.dataDirOfServer();
        check("MySQL's own @@datadir, without its slash: " + server, "/var/db/mysql".equals(server));
        check("  my.cnf's [mysqld] and MySQL's, checked together: " + SystemMysql84.checkedDataDir(), "/var/db/mysql".equals(SystemMysql84.checkedDataDir()));
        check("  the way back with a copy recorded there: /var/db/mysql", "/var/db/mysql".equals(SystemMysql84.rollbackDataDir("/var/db/mysql")));
        String r = refusal(() -> SystemMysql84.rollbackDataDir("/var/db/mysql84"));
        check("  with a copy recorded elsewhere: refused before anything is stopped: " + r, r != null && r.contains("/var/db/mysql84"));
        String log = SystemMysql84.mysqlErrorLog();
        check("the error log of this my.cnf: " + log, log.startsWith("/var/log/mysql/") || log.startsWith("/var/db/mysql/"));
    }

    static void sources() throws Exception {
        System.out.println("\n== 5. The sources ==");
        String back = Files.readString(Path.of("src/main/java/org/daemoxcp/web/handlers/system/Mysql84Backups.java"));
        int checked = back.indexOf("SystemMysql84.rollbackDataDir("), stop = back.indexOf("service mysql-server stop");
        check("the way back takes its folder from rollbackDataDir, before stopping MySQL",
                checked > 0 && stop > checked && !back.contains("SystemMysql84.mysqlDataDir()"));
        check("  the 8.4 data set aside under an English name", back.contains("\".84-discarded-\"") && !back.contains("scartato"));
        String up = Files.readString(Path.of("src/main/java/org/daemoxcp/web/handlers/system/Mysql84Upgrade.java"));
        // Its values as the script's arguments, never in its text (SHELL-VALUES, MAIL-PARITY.md stage 5).
        check("the upgrade records the folder in the copy's manifest",
                up.contains("SystemApi.run(\"printf '%s\\\\n%s\\\\n%s\\\\n' \\\"$1\\\" \\\"$2\\\" \\\"$3\\\" > \\\"$4\\\"/manifest.txt\",")
                        && up.contains("String.valueOf(originalFiles), String.valueOf(originalBytes), dataDir, backupDir);"));
        check("  copies only a folder of mysql's under /var/db",
                up.indexOf("SystemMysql84.dataDirIsMysqls(dataDir)") > 0
                        && up.indexOf("SystemMysql84.dataDirIsMysqls(dataDir)") < up.indexOf("MysqlDataCopy.copy("));
        check("  reads the log's tail as mysql, never root's tail", up.contains("SystemMysql84.errorLogTail(log)") && !up.contains("\"tail -3 \""));
        String pre = Files.readString(Path.of("src/main/java/org/daemoxcp/web/handlers/system/Mysql84Preflight.java"));
        check("the checks before compare my.cnf with MySQL's own folder", pre.contains("SystemMysql84.checkedDataDir()"));
    }
}
