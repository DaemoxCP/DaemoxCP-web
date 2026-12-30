package org.daemoxcp.web.system;

import org.daemoxcp.web.util.FileText;
import org.daemoxcp.web.util.Shell;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * MySQL accepts connections only from this machine, and without the X protocol, unless the administrator opens it
 * to other machines from the MySQL page (the "Remote connections" switch). Ported from DaemoxCP Mail
 * (system.MysqlListen).
 *
 * <p>Measured on the VM on 2026-11-24, after an install from the README: the panel's installer wrote
 * {@code bind-address = 0.0.0.0} under a {@code # Network} line, so 3306 was open on every address, and 33060 (the
 * X protocol, which nothing here uses) too, because my.cnf did not mention it. Both answered from another machine,
 * and pf had no rule to stop them.
 *
 * <p>What changes, in the [mysqld] section of my.cnf:
 * <ul>
 *   <li>the installer's old default, {@code # Network} followed by {@code bind-address = 0.0.0.0} exactly as
 *       MysqlScript wrote it until 2026-11-24, becomes 127.0.0.1 under the comment the installer writes now
 *       ({@link #NETWORK_COMMENT}). A bind-address written in any other way is a choice (the switch, a hand edit)
 *       and it stays as it is;</li>
 *   <li>no bind-address at all: 127.0.0.1 is added (MySQL's own default is every address);</li>
 *   <li>no mysqlx option: {@code mysqlx = OFF} is added (MySQL 8.4 manual, x-plugin-disabling);</li>
 *   <li>no secure-file-priv option: {@code secure-file-priv = NULL} is added (29/11/2026, security review, L4).
 *       MySQL 8.4 (server-system-variables): "If set to NULL, the server disables import and export operations"
 *       (LOAD DATA, SELECT ... INTO OUTFILE, LOAD_FILE()); its default is "platform specific", and FreeBSD's port
 *       leaves /var/db/mysql_secure/ (measured on the VM). Nothing in the panel uses them, and no site user has the
 *       FILE privilege; NULL keeps it so whatever a later port or a grant does. A value written by hand stays.</li>
 * </ul>
 * Then, as in the mail panel: {@code mysqld --validate-config} as the mysql user, the restart if MySQL is running,
 * and the checks (it answers, it listens only on 127.0.0.1 or ::1, nothing on 33060). If one fails, my.cnf goes
 * back as it was and MySQL is restarted again. At the second start there is nothing to do.
 */
public final class MysqlListen {

    private static final Logger LOGGER = Logger.getLogger(MysqlListen.class.getName());

    static Path myCnf = Path.of("/usr/local/etc/mysql/my.cnf");
    static final String MYSQLD = "/usr/local/libexec/mysqld";

    /** The comment above bind-address, written by the installer and by this class. */
    public static final String NETWORK_COMMENT =
            "# Network: 127.0.0.1 = only this machine (the default); * = every address, IPv4 and IPv6, set by the"
            + " \"Remote connections\" switch on the panel's MySQL page.";
    /** The comment above bind-address until 26/11/2026, when the switch wrote 0.0.0.0 (IPv4 only). */
    static final String NETWORK_COMMENT_IPV4 =
            "# Network: 127.0.0.1 = only this machine (the default); 0.0.0.0 = every address, set by the"
            + " \"Remote connections\" switch on the panel's MySQL page.";
    /**
     * What the "Remote connections" switch writes: every address of both families. MySQL 8.4: "*" is every IPv4
     * address and, when the host has IPv6, every IPv6 address; 0.0.0.0, written until 26/11/2026, is IPv4 only, so a
     * client coming over IPv6 got a reset although pf let it in.
     */
    public static final String REMOTE_ADDRESS = "*";

    /** The bind-address of the "Remote connections" switch: every address of both families, or this machine. */
    public static String bindFor(boolean remote) {
        return remote ? REMOTE_ADDRESS : "127.0.0.1";
    }

    /** my.cnf with the comment above bind-address brought up to date (0.0.0.0 became *). Pure. */
    public static String withCurrentComment(String text) {
        return text == null ? "" : text.replace(NETWORK_COMMENT_IPV4, NETWORK_COMMENT);
    }
    /** The comment above secure-file-priv, written by the installer and by this class. */
    public static final String SECURE_FILE_PRIV_COMMENT = "# No file read or written by SQL (LOAD DATA, SELECT ... INTO"
            + " OUTFILE, LOAD_FILE): nothing in the panel uses them.";
    /** The comment above mysqlx, written by the installer and by this class. */
    public static final String MYSQLX_COMMENT = "# The X protocol (port 33060): nothing in the panel uses it.";
    /** The comment above the lines this class adds to a my.cnf that misses them. */
    static final String ADDED_COMMENT = "# Added by " + Product.NAME
            + ": MySQL only from this machine, and no X protocol (port 33060).";

    /** The two lines the installer wrote until 2026-11-24 (MysqlScript). */
    static final String OLD_INSTALLER_COMMENT = "# Network";
    static final String OPEN_ADDRESS = "0.0.0.0";

    private static final Pattern SECTION = Pattern.compile("^\\s*\\[([^\\]]+)\\]\\s*$");
    private static final Pattern OPTION = Pattern.compile("^\\s*(?:loose[-_])?([A-Za-z0-9_-]+)\\s*(?:=\\s*(.*?))?\\s*$");

    private MysqlListen() {}

    /** The name of an option as MySQL understands it: lowercase, with '-' instead of '_'. */
    static String key(String option) {
        return option.toLowerCase(Locale.ROOT).replace('_', '-');
    }

    /**
     * The my.cnf this class wants, or null if there is nothing to change. Pure function.
     *
     * @param text the current my.cnf, or null if it is not there
     */
    static String harden(String text) {
        if (text == null)
            return "[mysqld]\n" + NETWORK_COMMENT + "\nbind-address = 127.0.0.1\n" + MYSQLX_COMMENT + "\nmysqlx = OFF\n"
                    + SECURE_FILE_PRIV_COMMENT + "\nsecure-file-priv = NULL\n";
        List<String> lines = new ArrayList<>(List.of(text.split("\n", -1)));
        int header = -1, last = -1, oldDefault = -1;
        boolean bind = false, mysqlx = false, filePriv = false;
        String section = "";
        for (int i = 0; i < lines.size(); i++) {
            String l = lines.get(i);
            Matcher s = SECTION.matcher(l);
            if (s.matches()) {
                section = s.group(1).trim().toLowerCase(Locale.ROOT);
                if (section.equals("mysqld") && header < 0) { header = i; last = i; }
                continue;
            }
            String t = l.trim();
            if (!section.equals("mysqld") || t.isEmpty() || t.startsWith("#") || t.startsWith(";")) continue;
            Matcher o = OPTION.matcher(l);
            if (!o.matches()) continue;
            String k = key(o.group(1));
            if (k.equals("bind-address")) {
                bind = true;
                // The installer's old default: the very lines it wrote, nothing else.
                if (OPEN_ADDRESS.equals(o.group(2)) && i > 0 && lines.get(i - 1).trim().equals(OLD_INSTALLER_COMMENT))
                    oldDefault = i;
            }
            if (k.equals("mysqlx") || k.equals("skip-mysqlx") || k.equals("mysqlx-bind-address")) mysqlx = true;
            if (k.equals("secure-file-priv")) filePriv = true;
            if (header >= 0 && i > last) last = i;
        }
        if (bind && mysqlx && filePriv && oldDefault < 0) return null;
        if (oldDefault >= 0) {
            lines.set(oldDefault - 1, NETWORK_COMMENT);
            lines.set(oldDefault, "bind-address = 127.0.0.1");
        }
        List<String> add = new ArrayList<>();
        if (!bind || !mysqlx) add.add(ADDED_COMMENT);
        if (!bind) add.add("bind-address = 127.0.0.1");
        if (!mysqlx) add.add("mysqlx = OFF");
        if (!filePriv) {
            add.add(SECURE_FILE_PRIV_COMMENT);
            add.add("secure-file-priv = NULL");
        }
        if (add.isEmpty()) return String.join("\n", lines);
        if (header < 0) {
            String joined = String.join("\n", lines);
            String sep = joined.endsWith("\n") || joined.isEmpty() ? "" : "\n";
            return joined + sep + "\n[mysqld]\n" + String.join("\n", add) + "\n";
        }
        lines.addAll(last + 1, add);
        return String.join("\n", lines);
    }

    /**
     * Where MySQL listens according to my.cnf: the bind-address of the [mysqld] section, or "" if there is none
     * (MySQL's own default, every address). Pure function.
     */
    static String bindAddress(String text) {
        return option(text, "bind-address");
    }

    /** The port of the [mysqld] section, 3306 if not written. Pure function. */
    static int port(String text) {
        String p = option(text, "port");
        return p.matches("[0-9]{1,5}") && Integer.parseInt(p) > 0 && Integer.parseInt(p) < 65536 ? Integer.parseInt(p) : 3306;
    }

    private static String option(String text, String wanted) {
        if (text == null) return "";
        String section = "", value = "";
        for (String l : text.split("\n")) {
            Matcher s = SECTION.matcher(l);
            if (s.matches()) { section = s.group(1).trim().toLowerCase(Locale.ROOT); continue; }
            String t = l.trim();
            if (!section.equals("mysqld") || t.isEmpty() || t.startsWith("#") || t.startsWith(";")) continue;
            Matcher o = OPTION.matcher(l);
            if (o.matches() && key(o.group(1)).equals(wanted)) value = o.group(2) == null ? "" : o.group(2);
        }
        return value;
    }

    /** Whether a my.cnf's text makes MySQL listen beyond this machine (no bind-address: every address). Pure. */
    public static boolean listensOutside(String text) {
        return !isLocal(bindAddress(text));
    }

    /** True if that bind-address keeps MySQL on this machine. Pure function. */
    static boolean isLocal(String bind) {
        String b = bind == null ? "" : bind.trim().toLowerCase(Locale.ROOT);
        return b.equals("127.0.0.1") || b.equals("::1") || b.equals("localhost");
    }

    /**
     * The MySQL port to open in pf, or -1: only when MySQL is installed and my.cnf opens it to other machines
     * (the "Remote connections" switch).
     */
    public static int remotePort() {
        try {
            if (!Files.isExecutable(Path.of(MYSQLD)) || !Files.isRegularFile(myCnf)) return -1;
            String text = FileText.read(myCnf);
            return isLocal(bindAddress(text)) ? -1 : port(text);
        } catch (Exception e) {
            return -1;
        }
    }

    /** At every start, as root (menu and service). */
    public static void ensureAtBoot() {
        if (Files.isExecutable(Path.of(MYSQLD))) HandEdits.tend(place());
    }

    /**
     * my.cnf as the panel would have it: the missing lines, and its own in place of a value somebody chose. Two are nobody's by
     * hand: every address (*, or 0.0.0.0 as it was written once), which the MySQL page writes to open it, and the folder FreeBSD's package lets SQL read and write files in. Pure.
     */
    static String panels(String text) {
        String t = harden(text) == null ? text : harden(text);
        t = HandEdits.replaced(t, "mysqld", "(?i)bind[-_]address\\s*=.*", "(?i)bind[-_]address\\s*=\\s*(127\\.0\\.0\\.1|::1|localhost|0\\.0\\.0\\.0|\\*)", "bind-address = 127.0.0.1");
        t = HandEdits.replaced(t, "mysqld", "(?i)(loose[-_])?mysqlx([-_]bind[-_]address)?(\\s*=.*)?", "(?i)(loose[-_])?(mysqlx\\s*=\\s*(0|off|false)|mysqlx[-_]bind[-_]address\\s*=\\s*(127\\.0\\.0\\.1|::1))", "mysqlx = OFF");
        return HandEdits.replaced(t, "mysqld", "(?i)secure[-_]file[-_]priv\\s*(=.*)?", "(?i)secure[-_]file[-_]priv\\s*=\\s*\"?(NULL|/var/db/mysql_secure)\"?", "secure-file-priv = NULL");
    }

    /** The administrator asked for the panel's values in place of those written by hand. */
    static void takeOver() throws Exception {
        String before = HandEdits.text(myCnf), after = panels(before);
        if (!after.equals(before) && !apply(before, after)) throw new java.io.IOException(myCnf + ": MySQL did not take the panel's values");
    }

    /** What my.cnf says of who reaches MySQL and what SQL may do with files: a value that is there stays its administrator's. */
    static HandEdits.Place place() {
        return HandEdits.Place.change("mysql-local", myCnf, text -> !Files.isExecutable(Path.of(MYSQLD)) ? text : panels(text), MysqlListen::write).before(MysqlListen::takeOver)
                .since(Redrawn.BEFORE);
    }

    private static void write() {
        try {
            String before = Files.exists(myCnf) ? FileText.read(myCnf) : null;
            String after = harden(before);
            if (after == null || after.equals(before)) return;
            apply(before, after);
        } catch (Throwable t) {
            LOGGER.warning("[MysqlListen] not applied: " + t.getMessage());
        }
    }

    static boolean apply(String before, String after) throws Exception {
        boolean running = Shell.run(Duration.ofSeconds(15), "service", "mysql-server", "status").success();
        write(after);
        Shell.Result valid = Shell.run(Duration.ofSeconds(120), "su", "-m", "mysql", "-c", MYSQLD + " --validate-config");
        if (!valid.success()) {
            putBack(before, false);
            LOGGER.warning("[MysqlListen] ROLLED_BACK: mysqld --validate-config refuses the new my.cnf ("
                    + firstLine(valid.outputTrim()) + "): nothing changed");
            return false;
        }
        if (!running) {
            LOGGER.info("[MysqlListen] DONE: my.cnf now keeps MySQL on this machine without the X protocol and without"
                    + " SQL reading or writing files; MySQL is not running, it applies at its next start");
            return true;
        }
        Shell.run(Duration.ofSeconds(180), "service", "mysql-server", "restart");
        String problem = verify(bindAddress(after));
        if (problem != null) {
            putBack(before, true);
            String again = waitForMysql() ? "MySQL answers again" : "MySQL DOES NOT ANSWER";
            LOGGER.warning("[MysqlListen] ROLLED_BACK: " + problem + "; my.cnf put back and MySQL restarted (" + again + ")");
            return false;
        }
        LOGGER.info("[MysqlListen] DONE: MySQL listens " + (isLocal(bindAddress(after)) ? "only on this machine"
                + " (to open it to other machines: the MySQL page, Remote connections)" : "where my.cnf says")
                + ", the X protocol (33060) is off, and SQL reads and writes no file (secure-file-priv "
                + option(after, "secure-file-priv") + ")");
        return true;
    }

    /** After the restart: MySQL answers, and it listens only where my.cnf says, never on 33060. */
    static String verify(String bind) throws InterruptedException {
        if (!waitForMysql()) return "MySQL does not answer after the restart";
        List<String> wrong = new ArrayList<>();
        for (String l : Shell.run(Duration.ofSeconds(15), "sockstat", "-46l").outputTrim().split("\n")) {
            String[] f = l.trim().split("\\s+");
            if (f.length < 6 || !f[1].startsWith("mysqld")) continue;
            String addr = f[5];
            boolean local = addr.startsWith("127.0.0.1:") || addr.startsWith("[::1]:") || addr.startsWith("::1:");
            if (addr.endsWith(":33060") || (isLocal(bind) && !local)) wrong.add(addr);
        }
        return wrong.isEmpty() ? null : "MySQL still listens on " + wrong;
    }

    /**
     * MySQL answers: mysqladmin ping exits 0 when the server runs, even with "Access denied" (MySQL 8.4 manual,
     * mysqladmin; measured on the VM on 2026-11-24), so it needs no password.
     */
    static boolean waitForMysql() throws InterruptedException {
        for (int i = 0; i < 60; i++) {
            if (Shell.run(Duration.ofSeconds(10), "mysqladmin", "--connect-timeout=3", "ping").success()) return true;
            Thread.sleep(1000);
        }
        return false;
    }

    private static void write(String text) throws Exception {
        if (myCnf.getParent() != null) Files.createDirectories(myCnf.getParent());
        AtomicReplace.textKeepingRights(myCnf, text, "rw-r--r--");
    }

    private static void putBack(String before, boolean restart) throws Exception {
        if (before == null) Files.deleteIfExists(myCnf); else write(before);
        if (restart) Shell.run(Duration.ofSeconds(180), "service", "mysql-server", "restart");
    }

    private static String firstLine(String s) {
        int i = s.indexOf('\n');
        return i < 0 ? s : s.substring(0, i);
    }
}
