package org.daemoxcp.web.system;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * MySQL's root never without its password (security review 01/12/2026, F59). Until then the installation made the data
 * folder with --initialize-insecure, started MySQL, slept five seconds and only then set root's password: in that time
 * any local user, a site's PHP included, could log in as root with no password and make an account of its own that
 * outlives the password. Now the password is given to the initialization itself (--init-file), so MySQL never accepts
 * a connection before root has it.
 *
 * <p>The script's own initialization block is run on a data folder of its own (the server's MySQL is not touched): then
 * a MySQL of the test, on that folder, without network and on a socket of its own, says whether root logs in without a
 * password (it must not) and with it (it must), with which plugin; the init file is gone, and nothing else is left.
 * Before that, the order in the script: the password reaches the initialization, the file is made with umask 077 in a
 * folder of a random name, and a failed initialization stops the script.
 *
 * Run it on the VM as root (it needs MySQL's programs and its user):
 *   java -cp tests:daemoxcp-web.jar org.daemoxcp.web.system.MysqlInitTest
 */
public class MysqlInitTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    public static void main(String[] args) throws Exception {
        String script = new org.daemoxcp.web.scripts.MysqlScript().getScriptContent();
        String block = block(script);
        order(script, block);
        if (Files.isExecutable(Path.of("/usr/local/libexec/mysqld"))) run(block);
        else System.out.println("  (no mysqld here: the initialization is run on the VM)");
        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    /** The script's block that makes the data folder: from its if to its fi. */
    static String block(String script) {
        String start = "if [ ! -d /var/db/mysql/mysql ]; then\n";
        int a = script.indexOf(start);
        int b = script.indexOf("\nfi\n", a);
        return a < 0 || b < 0 ? "" : script.substring(a, b + 4);
    }

    static void order(String script, String block) {
        System.out.println("\n== 1. The script ==");
        check("the block that makes the data folder is there", !block.isEmpty());
        int init = block.indexOf("--init-file=\"$MYSQL_INIT_DIR/init.sql\""), sql = block.indexOf("BY '$MYSQL_ROOT_PASSWORD';");
        check("  root's password goes to the initialization (--init-file), written before it", init > 0 && sql > 0 && sql < init);
        check("  the file in a folder of a random name, with umask 077, mysql's only, removed after",
                block.contains("mktemp -d /var/tmp/mysql-init.XXXXXX") && block.indexOf("umask 077") > 0 && block.indexOf("umask 077") < sql
                        && block.indexOf("chown mysql:mysql \"$MYSQL_INIT_DIR\" \"$MYSQL_INIT_DIR/init.sql\"") > sql
                        && block.lastIndexOf("rm -rf \"$MYSQL_INIT_DIR\"") > init);
        int trap = block.indexOf("trap 'rm -rf \"$MYSQL_INIT_DIR\"' EXIT");
        check("  and removed however the script ends, stopped too: the trap set before the password is written",
                trap > block.indexOf("mktemp") && trap < sql && block.indexOf("trap 'exit 1' HUP INT TERM") > trap && block.indexOf("trap 'exit 1' HUP INT TERM") < sql);
        check("  a failed initialization stops the script", block.indexOf("exit 1", init) > init);
        int start = script.indexOf("service mysql-server start");
        check("  MySQL starts only after", start > script.indexOf(block) + block.length() - 4);
    }

    static String sh(String command, String password) throws Exception {
        ProcessBuilder pb = new ProcessBuilder("/bin/sh", "-c", command).redirectErrorStream(true);
        if (password != null) pb.environment().put("MYSQL_ROOT_PASSWORD", password);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        p.waitFor();
        return out + "\n[exit " + p.exitValue() + "]";
    }

    static List<Path> initFolders() throws Exception {
        List<Path> out = new ArrayList<>();
        try (Stream<Path> s = Files.list(Path.of("/var/tmp"))) {
            s.filter(x -> x.getFileName().toString().startsWith("mysql-init.")).forEach(out::add);
        }
        return out;
    }

    static void run(String block) throws Exception {
        System.out.println("\n== 2. The initialization, on a data folder of the test ==");
        Path dir = Files.createTempDirectory(Path.of("/var/tmp"), "mysql-init-test-");
        String data = dir.resolve("db").toString(), sock = dir.resolve("run/s.sock").toString(), pid = dir.resolve("run/p.pid").toString();
        // A password with what the panel's alphabet allows and a shell must not touch: $ and %.
        String password = "Init-Pw-$x%1";
        // MySQL's configuration is not read here (--no-defaults): its error log and paths are the server's MySQL's.
        String ours = block.replace("/var/db/mysql", data)
                .replace("/usr/local/libexec/mysqld --initialize-insecure", "/usr/local/libexec/mysqld --no-defaults --initialize-insecure");
        List<Path> before = initFolders();
        sh("mkdir -p " + dir + "/run && chown -R mysql:mysql " + dir, null);
        String out = sh(ours, password);
        check("  (the test's copy reads no configuration)", ours.contains("mysqld --no-defaults --initialize-insecure"));
        check("the block ran: " + out.substring(Math.max(0, out.length() - 120)).replace('\n', ' '), out.endsWith("[exit 0]")
                && Files.isDirectory(Path.of(data, "mysql")));
        check("  its init file and folder are gone", initFolders().equals(before));
        String server = "/usr/local/libexec/mysqld --no-defaults --user=mysql --basedir=/usr/local --datadir=" + data
                + " --skip-networking --mysqlx=OFF --socket=" + sock + " --pid-file=" + pid + " --log-error=" + dir + "/run/err";
        Process mysqld = new ProcessBuilder("/bin/sh", "-c", "exec " + server).redirectErrorStream(true).start();
        try {
            for (int i = 0; i < 60 && !Files.exists(Path.of(sock)); i++) Thread.sleep(500);
            check("  a MySQL of the test on it, without network", Files.exists(Path.of(sock)));
            String none = sh("/usr/local/bin/mysql --no-defaults --socket=" + sock + " -u root -e 'SELECT 1'", null);
            check("root without a password: refused, from the first moment: " + none.replace('\n', ' '), none.contains("ERROR 1045"));
            Path opt = dir.resolve("opt.cnf");
            Files.writeString(opt, "[client]\npassword=\"" + password + "\"\n");
            String with = sh("/usr/local/bin/mysql --defaults-extra-file=" + opt + " --socket=" + sock + " -u root -N -e "
                    + "\"SELECT CURRENT_USER(), plugin FROM mysql.user WHERE user = 'root'; SELECT COUNT(*) FROM mysql.user WHERE user = ''\"", null);
            check("root with its password, caching_sha2_password, and no anonymous user: " + with.replace('\n', ' '),
                    with.startsWith("root@localhost\tcaching_sha2_password\n0\n"));
        } finally {
            if (Files.exists(Path.of(pid))) sh("kill " + Files.readString(Path.of(pid)).trim(), null);
            mysqld.waitFor(30, java.util.concurrent.TimeUnit.SECONDS);
            mysqld.destroyForcibly();
            sh("rm -rf " + dir, null);
        }
    }
}
