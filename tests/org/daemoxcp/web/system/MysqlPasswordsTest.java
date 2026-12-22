package org.daemoxcp.web.system;

import org.daemoxcp.web.scripts.MysqlScript;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * MySQL's passwords never on a command line nor in MYSQL_PWD (29/11/2026, security review, L1 and L2).
 *
 *  1. MysqlOptionFile's text: the [client] group, the password between double quotes ('#' would start a comment),
 *     every character the panel's passwords may have kept as it is, a double quote, a backslash or a control
 *     character refused;
 *  2. the file: in a new folder 0700 with a name nobody guesses, 0600, given as --defaults-extra-file; close()
 *     removes both; with MySQL's own my_print_defaults (on the VM) the password reads back exactly;
 *  3. no MYSQL_PWD left in the panel, and every client that takes the file gets it as its first option, as MySQL
 *     wants it;
 *  4. the installation of MySQL: the root password from the environment, unset before anything else runs, never $1.
 *
 * From the project's folder (it reads src/):
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.MysqlPasswordsTest
 */
public class MysqlPasswordsTest {

    private static int failures = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failures++;
    }

    static boolean refused(String password) {
        try {
            MysqlOptionFile.text(password);
            return false;
        } catch (IllegalArgumentException e) {
            return true;
        }
    }

    public static void main(String[] args) throws Exception {
        Path base = Files.createTempDirectory("mysql-passwords");
        Path savedBase = MysqlOptionFile.base;
        try {
            text();
            MysqlOptionFile.base = base;
            file(base);
        } finally {
            MysqlOptionFile.base = savedBase;
            try (Stream<Path> s = Files.walk(base)) { s.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete()); }
        }
        sources();
        installer();
        System.out.println(failures == 0 ? "\nALL OK" : "\n" + failures + " CHECKS FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    static void text() {
        System.out.println("== 1. The option file's text ==");
        String every = "aZ09!@#$%^&*()_+-=[]{}|;:,.?";
        check("the [client] group, the password between double quotes, every allowed character as it is",
                MysqlOptionFile.text(every).equals("[client]\npassword=\"" + every + "\"\n"));
        check("  every character the site passwords may have (SecurityUtils) is accepted",
                org.daemoxcp.web.webserver.SecurityUtils.isValidPassword(every) && !refused(every));
        check("  null: an empty password", MysqlOptionFile.text(null).equals("[client]\npassword=\"\"\n"));
        check("a double quote, a backslash, a line break, a tab, DEL: refused",
                refused("a\"b") && refused("a\\b") && refused("a\nb") && refused("a\rb") && refused("a\tb") && refused("a\u007fb"));
    }

    static void file(Path base) throws Exception {
        System.out.println("\n== 2. The file ==");
        String password = "Pw#with;$hash(9)";
        Path dir, cnf;
        String option, shell;
        try (MysqlOptionFile f = MysqlOptionFile.of(password)) {
            cnf = f.file();
            dir = cnf.getParent();
            option = f.option();
            shell = f.shellOption();
            check("a new folder in the base, 0700, with a name nobody guesses", dir.getParent().equals(base)
                    && dir.getFileName().toString().matches("mysql-option-[0-9]{6,}")
                    && PosixFilePermissions.toString(Files.getPosixFilePermissions(dir)).equals("rwx------"));
            check("  the file 0600 with the text", PosixFilePermissions.toString(Files.getPosixFilePermissions(cnf)).equals("rw-------")
                    && Files.readString(cnf).equals(MysqlOptionFile.text(password)));
            check("  --defaults-extra-file= the file, and between single quotes for sh", option.equals("--defaults-extra-file=" + cnf)
                    && shell.equals("'" + option + "'"));
            Path printer = Path.of("/usr/local/bin/my_print_defaults");
            if (Files.isExecutable(printer)) {
                Process p = new ProcessBuilder(printer.toString(), option, "--show", "client").redirectErrorStream(true).start();
                String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                p.waitFor();
                check("MySQL's own my_print_defaults reads the password back exactly ('#' and ';' included)",
                        out.lines().anyMatch(l -> l.equals("--password=" + password)));
            } else {
                System.out.println("  (no my_print_defaults here: MySQL's own reading is checked on the VM)");
            }
        }
        check("close(): the file and its folder gone", !Files.exists(cnf) && !Files.exists(dir));
        MysqlOptionFile again = MysqlOptionFile.of("x");
        again.close();
        again.close();
        check("  a second close is harmless", !Files.exists(again.file()));
        List<Path> left = new ArrayList<>();
        try (Stream<Path> s = Files.list(base)) { s.forEach(left::add); }
        check("  nothing left in the base", left.isEmpty());
    }

    static void sources() throws Exception {
        System.out.println("\n== 3. No MYSQL_PWD left, and the file first ==");
        List<String> withPwd = new ArrayList<>();
        List<String> notFirst = new ArrayList<>();
        int uses = 0;
        // A command line: "mysql " + ..., "mysql -..., | mysql (in a pipeline), "mysqldump", ... (a ProcessBuilder).
        // Since ROOT-REDUCTION.md stage 5 the SQL import's lines are MysqlClient's (List.of(MYSQL, optionFileOption, ...)) and
        // mysqldump is started by its absolute path (MysqlClient.MYSQLDUMP, options.option(), ...); since the security review
        // of 01/12/2026 so is mysql as root (MysqlClient.MYSQL, options.option(), then MysqlLocal.cliSocket()); since
        // 18/12/2026 MysqlBackup names mysqldump by its field (List.of(program, options.option(), ...)), which a test can
        // replace with one that hangs (CommandTimeLimitTest).
        Pattern use = Pattern.compile("(\"mysql \" \\+ |\"mysql -|\\| mysql |\"mysqldump\", |MysqlClient\\.MYSQLDUMP, |MysqlClient\\.MYSQL, |List\\.of\\(MYSQL, |List\\.of\\(program, )([^\\n]{0,40})");
        try (Stream<Path> s = Files.walk(Path.of("src/main/java"))) {
            for (Path p : (Iterable<Path>) s.filter(x -> x.toString().endsWith(".java"))::iterator) {
                String text = Files.readString(p, StandardCharsets.UTF_8);
                if (text.contains("\"MYSQL_PWD\"")) withPwd.add(p.getFileName().toString());
                if (!text.contains("MysqlOptionFile.of(") && !p.getFileName().toString().equals("MysqlClient.java")) continue;
                Matcher m = use.matcher(text);
                while (m.find()) {
                    uses++;
                    String how = m.group(1), after = m.group(2);
                    boolean first = how.equals("\"mysql \" + ") ? after.startsWith("options.shellOption()")
                            : how.equals("| mysql ") ? after.startsWith("\" + options.shellOption()")
                            : how.equals("MysqlClient.MYSQLDUMP, ") || how.equals("MysqlClient.MYSQL, ") ? after.startsWith("options.option()")
                            : how.equals("List.of(MYSQL, ") ? after.startsWith("optionFileOption")
                            : how.equals("List.of(program, ") ? after.startsWith("options.option()")
                            : how.equals("\"mysqldump\", ") && after.startsWith("options.option()");
                    if (!first) notFirst.add(p.getFileName() + ": " + m.group());
                }
            }
        }
        check("no MYSQL_PWD put in a process's environment: " + withPwd, withPwd.isEmpty());
        check("every mysql / mysqldump of the files that use the option file takes it as its first option (" + uses
                + " command lines): " + notFirst, notFirst.isEmpty() && uses >= MIN_USES);
    }

    /** The command lines the scan must find at least (it found 8 before stage 5 moved the import's into MysqlClient). */
    static final int MIN_USES = 4;

    static void installer() {
        System.out.println("\n== 4. The installation of MySQL ==");
        String script = new MysqlScript().getScriptContent();
        String var = MysqlScript.ROOT_PASSWORD_VARIABLE;
        int take = script.indexOf("MYSQL_ROOT_PASSWORD=\"${" + var + "}\""), unset = script.indexOf("unset " + var),
                pkg = script.indexOf("pkg install"), use = script.indexOf("BY '$MYSQL_ROOT_PASSWORD'");
        check("the root password from the environment, unset before pkg or anything else runs", take > 0 && take < unset && unset < pkg);
        check("  an empty one stops the script before anything", script.indexOf("exit 1", unset) < pkg
                && script.contains("if [ -z \"${MYSQL_ROOT_PASSWORD}\" ]; then"));
        check("  used where it was", use > pkg);
        check("never an argument: no $1 in the script", !script.contains("$1"));
    }
}
