package org.daemoxcp.web.system;

import org.daemoxcp.web.util.Shell;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.GroupPrincipal;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.function.BooleanSupplier;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * A new my.cnf in place only if MySQL takes it, and the one of before back if MySQL does not start with it (25/12/2026).
 *
 * <p>Until then the MySQL settings page wrote the text and restarted MySQL, whatever the text said; and FreeBSD's rc.d
 * script answers 0 to "restart" also when mysqld did not start (its mysql_poststart waits fifteen seconds for the pid
 * file and returns 0): one wrong word left MySQL down, with the sites that use it, and the page said "saved and
 * restarted". Now the text is first given to {@code mysqld --validate-config}, as the mysql user, in a file of its own:
 * refused, nothing is written and MySQL's words are shown. What only the start tells (a value the machine has no room
 * for) is told by the start: MySQL that does not answer gets the text of before, and is started again.
 */
public final class MysqlConfigChange {

    private static final Logger LOGGER = Logger.getLogger(MysqlConfigChange.class.getName());
    static final String MYSQLD = "/usr/local/libexec/mysqld";
    private static final Duration CHECK = Duration.ofMinutes(2);
    /** The file a check gives mysqld, with Java's own number in the middle. */
    private static final Pattern TRIALS = Pattern.compile("\\.my\\.cnf\\.[0-9]{1,20}\\.check");
    /** How long a MySQL that is starting is waited for: after a crash it first puts its data in order. */
    private static final Duration ANSWER = Duration.ofMinutes(5);

    private MysqlConfigChange() {}

    /** What became of the new text: in use, refused before anything was written, taken back, or taken back with MySQL still down. */
    public enum Done { SAVED, REFUSED, PUT_BACK, DOWN }

    /** With MySQL's words when it refused the text. */
    public record Outcome(Done done, String why) {
        public boolean saved() { return done == Done.SAVED; }

        /** For the audit log: "restarted=true", or what happened instead. */
        public String audit() {
            return switch (done) {
                case SAVED -> "restarted=true";
                case REFUSED -> "restarted=false refused";
                case PUT_BACK -> "restarted=false put back";
                case DOWN -> "restarted=false put back, MySQL down";
            };
        }
    }

    /** MySQL's opinion of a my.cnf: null when it takes it, its words when it does not. */
    public interface Checker { String refusal(Path myCnf, byte[] text) throws IOException; }
    /** Replaced by the tests that have no MySQL of their own. */
    public static volatile Checker checker = MysqlConfigChange::refusal;

    /**
     * The text checked, written, and in use after the restart; {@code restart} (null: MySQL is not restarted) says
     * whether MySQL answers again.
     */
    public static Outcome apply(Path myCnf, byte[] next, BooleanSupplier restart) throws IOException {
        String why = checker.refusal(myCnf, next);
        if (why != null) return new Outcome(Done.REFUSED, why);
        byte[] before = Files.exists(myCnf) ? Files.readAllBytes(myCnf) : null;
        write(myCnf, next);
        if (restart == null || restart.getAsBoolean()) return new Outcome(Done.SAVED, "");
        if (before == null) Files.deleteIfExists(myCnf); else write(myCnf, before);
        boolean back = restart.getAsBoolean();
        LOGGER.warning("[MysqlConfigChange] ROLLED_BACK: MySQL did not start with the new my.cnf; the one of before is back, and MySQL "
                + (back ? "answers again" : "DOES NOT ANSWER"));
        return new Outcome(back ? Done.PUT_BACK : Done.DOWN, "");
    }

    /**
     * my.cnf written with the text. One that was there keeps its rights; a new one is root's and readable by mysqld
     * (rw-r--r--, MysqlTlsConf.RIGHTS), whatever the panel's umask (077): mysqld reads its option files as mysql, and
     * one it cannot read is skipped. Until 05/12/2026 a new one was the panel's alone.
     */
    public static void write(Path file, byte[] content) throws IOException {
        // Whole, or as it was: with the disk full an empty my.cnf would stop MySQL. A link stays, what it leads to is written.
        Path real = Files.isSymbolicLink(file) && Files.exists(file) ? file.toRealPath() : file;
        AtomicReplace.bytesKeepingRights(real, content, MysqlTlsConf.RIGHTS);
    }

    /** The text given to {@code mysqld --validate-config} in a file beside my.cnf, root's and mysql's to read. */
    private static String refusal(Path myCnf, byte[] text) throws IOException {
        if (!Files.isExecutable(Path.of(MYSQLD))) return null;
        Path folder = (Files.isSymbolicLink(myCnf) && Files.exists(myCnf) ? myCnf.toRealPath() : myCnf).getParent();
        // A check the panel was stopped in the middle of left its copy of the text: gone with the next one.
        AtomicReplace.removeLeftovers(folder, TRIALS, Instant.now());
        Path trial = Files.createTempFile(folder, ".my.cnf.", ".check", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        try {
            Files.write(trial, text);
            GroupPrincipal mysql = trial.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByGroupName("mysql");
            PosixFileAttributeView view = Files.getFileAttributeView(trial, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
            view.setGroup(mysql);
            view.setPermissions(PosixFilePermissions.fromString("rw-r-----"));
            // Its errors here, wherever the text says they go.
            Shell.Result r = RunAs.run(CHECK, "mysql", "mysql", MYSQLD, "--defaults-file=" + trial,
                    "--validate-config", "--log-error=stderr");
            return r.success() ? null : r.timedOut() ? "mysqld --validate-config: no answer" : words(r.output(), trial.toString());
        } finally {
            Files.deleteIfExists(trial);
        }
    }

    /**
     * MySQL's words on a my.cnf it refuses: its errors, without the date and the codes in front, at most three, the
     * checked file's name never in them (r19). Pure.
     */
    static String words(String output, String trial) {
        java.util.List<String> said = new java.util.ArrayList<>();
        for (String line : String.valueOf(output).replace(trial, "my.cnf").split("\n")) {
            String t = line.strip();
            // "2026-12-25T09:10:11.123456Z 0 [ERROR] [MY-000067] [Server] unknown variable 'a=b'."
            if (!t.contains("[ERROR]") && !t.toLowerCase(java.util.Locale.ROOT).contains("error:")) continue;
            t = t.replaceFirst("^.*?\\[ERROR\\]\\s*(\\[[^\\]]*\\]\\s*)*", "").replaceFirst("^(/\\S*/)?mysqld: ", "").replaceAll("[^\\x20-\\x7E]", "?");
            if (!t.isEmpty() && !t.equals("Aborting") && !said.contains(t)) said.add(t.length() > 200 ? t.substring(0, 200) + "..." : t);
            if (said.size() == 3) break;
        }
        return said.isEmpty() ? "mysqld --validate-config" : String.join(" ", said);
    }

    /**
     * After "service mysql-server restart", which answers 0 also when mysqld did not start: true once MySQL answers,
     * false as soon as no mysqld has been running for some seconds, or after {@link #ANSWER}. mysqladmin's ping needs
     * no password: a refused account is an answer too.
     */
    public static boolean answers() {
        long end = System.nanoTime() + ANSWER.toNanos();
        int gone = 0;
        while (System.nanoTime() < end) {
            if (Shell.run(Duration.ofSeconds(10), "mysqladmin", "--connect-timeout=3", "ping").success()) return true;
            gone = Shell.run(Duration.ofSeconds(10), "pgrep", "-x", "mysqld").success() ? 0 : gone + 1;
            if (gone >= 5) return false;
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    /** The text as bytes, as the pages send it. */
    public static byte[] bytes(String text) { return text.getBytes(StandardCharsets.UTF_8); }
}
