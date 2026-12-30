package org.daemoxcp.web.handlers.system;

import java.sql.ResultSet;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.util.FileText;
import org.json.JSONArray;

/**
 * What the parts of MySQL's move from 8.0 to 8.4 share: where mysqld's data and its log are, the packages' names, a
 * query as root. The parts are {@link Mysql84Config} (my.cnf), {@link Mysql84Preflight} (the checks before),
 * {@link Mysql84Upgrade} (the move in a job) and {@link Mysql84Backups} (the copies and the way back).
 *
 * <p>Actions of {@link SystemApi}, answered from its table (CLASS-SPLIT.md, stages 3 and 4).
 */
final class SystemMysql84 {

    private SystemMysql84() {}

    /**
     * A count a command wrote: its digits alone, -1 when it wrote anything else (nothing, an error, a word). Until
     * 18/12/2026 every character but the digits was dropped and nothing was 0: a count not read passed for a count of
     * none, and a copy and its fingerprint both unread matched (DaemoxCP Mail's pull request 354, MAIL-PARITY.md).
     */
    static long count(String s) {
        String t = s == null ? "" : s.strip();
        return t.matches("[0-9]{1,18}") ? Long.parseLong(t) : -1;
    }

    /** A count for a line of the job's log: "-" when it was not read. */
    static String shown(long n) {
        return n < 0 ? "-" : String.valueOf(n);
    }

    /** Runs a query as root with the panel's password, in an option file of its own (MysqlOptionFile). */
    static String mysqlOut(String sql) {
        String pw = "";
        try (ResultSet rs = Main.dbManager.get_data_config()) {
            if (rs.next()) pw = org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword();
        } catch (Exception ignored) {}
        try (org.daemoxcp.web.system.MysqlOptionFile options = org.daemoxcp.web.system.MysqlOptionFile.of(pw)) {
            // One argument each, no shell; MySQL's socket checked just before to be MySQL's (MysqlLocal, security review
            // 01/12/2026).
            java.util.List<String> cmd = new java.util.ArrayList<>(java.util.List.of(org.daemoxcp.web.system.MysqlClient.MYSQL, options.option()));
            cmd.addAll(org.daemoxcp.web.db.MysqlLocal.cliSocket());
            cmd.addAll(java.util.List.of("-u", "root", "-N", "-B", "-e", sql));
            // Its rows only (an error line read as a row would be a value), read beside the wait: until 18/12/2026 they
            // were read to their end first, and a mysql that hung was never stopped.
            org.daemoxcp.web.util.Shell.Result r = org.daemoxcp.web.util.Shell.runOutputOnly(java.time.Duration.ofSeconds(30),
                    cmd.toArray(new String[0]));
            // What it wrote whatever its exit code, as before; nothing when it was not run or did not end in time.
            return r.timedOut() || r.exitCode() == -2 || r.exitCode() == -3 ? "" : r.outputTrim();
        } catch (Exception e) { return ""; }
    }

    /**
     * The names that are not empty, as a script's values ("$@"): an empty one would be a word pkg refuses, where the
     * line of before, built by joining, simply had nothing (a server with no separate client package).
     */
    static String[] named(String... names) {
        return java.util.Arrays.stream(names).filter(n -> n != null && !n.isEmpty()).toArray(String[]::new);
    }

    /** Name of the mysqlNN-server (or -client) package actually installed. */
    static String mysqlPkg(String role) {
        // The expression built here and given whole, as one value (grep -E "$1").
        return SystemApi.out("pkg query %n 2>/dev/null | grep -E \"$1\" | head -1", "^mysql[0-9]+-" + role + "$");
    }

    /** MySQL's data folder when my.cnf does not name one: FreeBSD's port and the installation use it. */
    static final String DEFAULT_DATA_DIR = "/var/db/mysql";

    /** The folder of MySQL's logs the installation makes (mysql:mysql). */
    static final String LOG_DIR = "/var/log/mysql";

    /**
     * The data folders the panel acts on as root: MySQL's own, under /var/db, named mysql and maybe more (security review
     * 01/12/2026, F44). Until then any absolute path written in my.cnf was taken, in any group of it: an administrator
     * (services.manage) wrote {@code [panel-notes] datadir=/etc}, mysqld never read it, and the way back to 8.0 moved
     * everything in /etc aside as root and gave /etc to mysql.
     */
    static final java.util.regex.Pattern DATA_DIR = java.util.regex.Pattern.compile("/var/db/mysql[A-Za-z0-9._-]{0,32}");

    /** The groups of my.cnf that mysqld reads (8.0 and 8.4): what is written elsewhere is not mysqld's. */
    static final java.util.Set<String> SERVER_GROUPS = java.util.Set.of("mysqld", "server", "mysqld-8.0", "mysqld-8.4");

    /**
     * The value of an option as mysqld reads it from this my.cnf: only in {@link #SERVER_GROUPS}, the last one written
     * winning; {@code -} and {@code _} the same in its name, the {@code loose-} prefix allowed, the quotes and a comment
     * after the value removed. "" if it is not there. Pure.
     */
    static String serverOption(String text, String name) {
        String want = name.toLowerCase(java.util.Locale.ROOT).replace('-', '_');
        String value = "";
        boolean inServer = false;
        for (String raw : text.split("\n", -1)) {
            String l = raw.strip();
            if (l.isEmpty() || l.startsWith("#") || l.startsWith(";")) continue;
            if (l.startsWith("[")) {
                int close = l.indexOf(']');
                inServer = close > 0 && SERVER_GROUPS.contains(l.substring(1, close).strip().toLowerCase(java.util.Locale.ROOT));
                continue;
            }
            if (!inServer) continue;
            int eq = l.indexOf('=');
            String key = (eq < 0 ? l : l.substring(0, eq)).strip().toLowerCase(java.util.Locale.ROOT).replace('-', '_');
            if (key.startsWith("loose_")) key = key.substring("loose_".length());
            if (!key.equals(want)) continue;
            String v = eq < 0 ? "" : l.substring(eq + 1).strip();
            if (v.length() >= 2 && (v.charAt(0) == '"' || v.charAt(0) == '\'') && v.charAt(v.length() - 1) == v.charAt(0)) {
                v = v.substring(1, v.length() - 1);
            } else {
                int hash = v.indexOf('#');
                if (hash >= 0) v = v.substring(0, hash).strip();
            }
            value = v;
        }
        return value;
    }

    /** my.cnf's text, "" if there is none. */
    static String mycnf() {
        try {
            return FileText.read(java.nio.file.Path.of(SystemApi.MYCNF));
        } catch (java.io.IOException | RuntimeException e) {
            return "";
        }
    }

    /** A path without the slash at its end. */
    static String withoutSlash(String d) {
        return d.length() > 1 && d.endsWith("/") ? d.substring(0, d.length() - 1) : d;
    }

    /** Whether the panel may act on this data folder as root ({@link #DATA_DIR}). Pure. */
    static boolean dataDirAllowed(String d) {
        return d != null && org.daemoxcp.web.security.SafeNames.absolutePath(d) && DATA_DIR.matcher(withoutSlash(d)).matches();
    }

    /**
     * The data folder in my.cnf's [mysqld] (the default if it names none). It goes into du, find, cp, mkdir and mv as
     * root, and my.cnf is written from the MySQL page: only one of {@link #DATA_DIR}, otherwise IllegalStateException.
     */
    static String mysqlDataDir() {
        return dataDirOf(mycnf());
    }

    /** The same, from this text of my.cnf. Pure. */
    static String dataDirOf(String mycnf) {
        String d = serverOption(mycnf, "datadir");
        if (d.isEmpty()) return DEFAULT_DATA_DIR;
        if (!dataDirAllowed(d))
            throw new IllegalStateException(I18n.tr("server.mysql.badDataDir", java.util.Map.of("file", SystemApi.MYCNF, "allowed", DEFAULT_DATA_DIR)));
        return withoutSlash(d);
    }

    /** The data folder the running MySQL uses ({@code @@datadir}, without its last slash); "" if it does not answer. */
    static String dataDirOfServer() {
        return withoutSlash(mysqlOut("SELECT @@datadir;").strip());
    }

    /**
     * The data folder, checked: the one of my.cnf, and the one MySQL uses if it answers, which must be the same (the
     * service's rc.conf can give mysqld another one, and then my.cnf does not say where the data is). Otherwise
     * IllegalStateException, and nothing is done.
     */
    static String checkedDataDir() {
        return sameDataDir(mysqlDataDir(), dataDirOfServer());
    }

    /** {@code cnf}, if MySQL's ({@code server}, "" when it does not answer) is the same. Pure. */
    static String sameDataDir(String cnf, String server) {
        if (!server.isEmpty() && !server.equals(cnf))
            throw new IllegalStateException(I18n.tr("server.mysql.dataDirDiffers", java.util.Map.of("file", cnf, "server", server)));
        return cnf;
    }

    /**
     * Where the way back to 8.0 puts the copy (security review 01/12/2026, F44): the data folder recorded in the copy when
     * it was taken ({@code recorded}, "" for a copy made before 05/12/2026), which must be the one of my.cnf's [mysqld]
     * and the one MySQL uses if it answers ({@link #checkedDataDir}), one of {@link #DATA_DIR}, and a real folder of
     * mysql's. Otherwise IllegalStateException, before anything is stopped or moved.
     */
    static String rollbackDataDir(String recorded) {
        String d = recordedDataDir(checkedDataDir(), recorded);
        if (!dataDirIsMysqls(d)) throw new IllegalStateException(I18n.tr("server.mysql.dataDirNotMysqls", java.util.Map.of("dir", d)));
        return d;
    }

    /** {@code checked}, if the copy recorded none or the same one, of {@link #DATA_DIR}. Pure. */
    static String recordedDataDir(String checked, String recorded) {
        if (!recorded.isEmpty()) {
            if (!dataDirAllowed(recorded))
                throw new IllegalStateException(I18n.tr("server.mysql.badDataDir", java.util.Map.of("file", "manifest.txt", "allowed", DEFAULT_DATA_DIR)));
            if (!withoutSlash(recorded).equals(checked))
                throw new IllegalStateException(I18n.tr("server.mysql.dataDirNotRecorded", java.util.Map.of("copy", withoutSlash(recorded), "file", checked)));
        }
        return checked;
    }

    /** Whether this data folder is a real folder of mysql's, not a link nor someone else's. */
    static boolean dataDirIsMysqls(String d) {
        try {
            java.nio.file.Path p = java.nio.file.Path.of(d);
            return java.nio.file.Files.isDirectory(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                    && "mysql".equals(java.nio.file.Files.getOwner(p, java.nio.file.LinkOption.NOFOLLOW_LINKS).getName());
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * MySQL's error log, to show the progress of its first start (security review 01/12/2026, F71): the log_error of
     * my.cnf's [mysqld] when it is in {@link #LOG_DIR} or in the data folder (a name alone is in the data folder, as
     * mysqld reads it), otherwise mysqld's default, {@code <data folder>/<host>.err}. Until then any path of any group was
     * taken, and root showed its last lines in the job's log: {@code log_error=/etc/master.passwd} under a group mysqld
     * never reads.
     */
    static String mysqlErrorLog() {
        String cnf = mycnf();
        String dir;
        try {
            dir = dataDirOf(cnf);
        } catch (IllegalStateException e) {
            dir = DEFAULT_DATA_DIR;
        }
        String chosen = errorLogOf(cnf, dir);
        if (chosen != null) return chosen;
        String h = SystemApi.out("hostname");
        return dir + "/" + (org.daemoxcp.web.security.SafeNames.hostName(h) ? h : "mysql") + ".err";
    }

    /** The log_error of this my.cnf, if it is one the panel reads ({@link #mysqlErrorLog}); null otherwise. Pure. */
    static String errorLogOf(String mycnf, String dataDir) {
        String d = serverOption(mycnf, "log_error");
        if (d.isEmpty()) return null;
        if (!d.startsWith("/")) d = dataDir + "/" + d;
        if (!org.daemoxcp.web.security.SafeNames.absolutePath(d) || d.endsWith("/")) return null;
        for (String folder : new String[]{LOG_DIR, dataDir})
            if (d.startsWith(folder + "/") && d.length() > folder.length() + 1) return d;
        return null;
    }

    /** The last three lines of MySQL's error log, read as mysql (F71): never as root, whatever the log is a link to. */
    static String errorLogTail(String log) {
        if (!org.daemoxcp.web.security.SafeNames.absolutePath(log)) return "";
        return org.daemoxcp.web.system.RunAs.run(java.time.Duration.ofSeconds(10), "mysql", "mysql",
                "/usr/bin/tail", "-n", "3", "--", log).outputTrim();
    }

    /** JSONArray of strings -> list, so they can be joined with String.join. */
    static java.util.List<String> jsonArrayToList(JSONArray a) {
        java.util.List<String> l = new java.util.ArrayList<>();
        for (int i = 0; i < a.length(); i++) l.add(a.optString(i, ""));
        return l;
    }
}
