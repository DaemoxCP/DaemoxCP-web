package org.daemoxcp.web.handlers.system;

import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.util.Shell;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * MySQL's data folder copied and moved by the user mysql, never by root.
 *
 * <p>mysql owns every entry of its data folder, and whoever owns a folder can put in it a symbolic link or a hard link
 * to any file of the same file system (FreeBSD lets anyone hard-link another user's file). Root that copied the
 * folder by those names copied the files they pointed to: a hard link to {@code /etc/master.passwd} put there by a
 * mysql taken over became a copy of it in the cold copy, and the way back to 8.0 then gave every restored file to
 * mysql. Done as mysql, a link to a file mysql cannot read stops the copy, and one to a file it can read gives it
 * nothing it did not have.
 *
 * <p>An entry at the top of the data folder that is not mysql's (the {@code lost+found} of a UFS file system mounted
 * there, or a hard link to a file of someone else's) is neither copied nor moved, and is said; one deeper inside a
 * folder of mysql's stops the step before anything is touched, because mysql could neither copy nor move it.
 *
 * <p>The commands run through chroot(8) with root {@code /}, the user mysql and only its group: no shell, no PAM, the
 * values as arguments. The folders mysql writes in are made by root first, in folders of root's, and given to mysql
 * by their full path: nobody but root can put anything in their place there.
 */
final class MysqlDataCopy {

    private MysqlDataCopy() {}

    /** MySQL's user and group, made by the mysql*-server package. */
    static final String USER = "mysql";

    /**
     * How long a copy or a move may take. MySQL is stopped meanwhile: past this the copy is stopped and the upgrade
     * does not go on (a partial copy is not a way back).
     */
    static final Duration LIMIT = Duration.ofHours(2);

    /** How many names a message lists at most. */
    static final int NAMES = 5;

    /** The command line that runs cmd as mysql with only its group, without a shell or PAM. Pure. */
    static List<String> asMysql(String... cmd) {
        List<String> c = new ArrayList<>(List.of("/usr/sbin/chroot", "-u", USER, "-g", USER, "-G", USER, "/"));
        c.addAll(List.of(cmd));
        return c;
    }

    private static Shell.Result runAsMysql(Duration limit, String... cmd) {
        return Shell.run(limit, asMysql(cmd).toArray(new String[0]));
    }

    /** What a step did: whether it went through, and if not what went wrong, in a line. */
    record Outcome(boolean ok, String error) {
        static final Outcome OK = new Outcome(true, "");

        static Outcome failed(String error) { return new Outcome(false, error); }
    }

    /**
     * A data folder as root reads it, without following any link.
     *
     * @param skipped entries at the top that are not mysql's: neither copied nor moved (at most {@link #NAMES})
     * @param foreign entries deeper inside that are not mysql's: the step cannot be done (at most {@link #NAMES})
     * @param files   regular files inside the top entries of mysql's
     * @param bytes   their size
     * @param error   why the folder could not be read; empty if it was
     */
    record Survey(List<String> skipped, List<String> foreign, long files, long bytes, String error) {
        boolean ok() { return error.isEmpty(); }
    }

    /** {@link Survey} of {@code dir}. */
    static Survey survey(String dir) {
        Path top = Path.of(dir);
        if (!ownedBy(top, USER)) return new Survey(List.of(), List.of(), 0, 0, dir + " is not a folder of mysql's");
        // Depth 1 not mysql's: said and pruned. Deeper, not mysql's: said. Regular files under the rest: counted.
        Shell.Result r = Shell.run(Duration.ofMinutes(30), "/usr/bin/find", dir, "-mindepth", "1",
                "(", "-depth", "1", "(", "!", "-user", USER, "-o", "!", "-group", USER, ")", "-prune", "-exec",
                "/bin/echo", "skipped", "{}", ";", ")",
                "-o", "(", "!", "-user", USER, "-o", "!", "-group", USER, ")", "-exec", "/bin/echo", "foreign", "{}", ";",
                "-o", "-type", "f", "-exec", "/usr/bin/stat", "-f", "file %z", "{}", "+");
        if (!r.success()) return new Survey(List.of(), List.of(), 0, 0, "cannot read " + dir + ": " + firstLines(r.outputTrim()));
        List<String> skipped = new ArrayList<>(), foreign = new ArrayList<>();
        long files = 0, bytes = 0;
        for (String l : r.output().split("\n")) {
            if (l.startsWith("file ")) {
                files++;
                try { bytes += Long.parseLong(l.substring(5).strip()); } catch (NumberFormatException e) { /* not a size */ }
            } else if (l.startsWith("skipped ")) {
                if (skipped.size() < NAMES) skipped.add(l.substring(8));
            } else if (l.startsWith("foreign ")) {
                if (foreign.size() < NAMES) foreign.add(l.substring(8));
            }
        }
        return new Survey(List.copyOf(skipped), List.copyOf(foreign), files, bytes, "");
    }

    /**
     * Why mysql cannot copy the data folder {@code dataDir} as {@code s} found it; empty if it can. Entries at the top
     * that are not mysql's are left out of the copy and do not stop it.
     */
    static String copyRefusal(String dataDir, Survey s) {
        if (!s.ok()) return s.error();
        if (!s.foreign().isEmpty())
            return I18n.tr("server.mysql.foreignInside", java.util.Map.of("dir", dataDir, "list", String.join(", ", s.foreign())));
        return "";
    }

    /**
     * Why the copy {@code copyDir} cannot be put back into {@code dataDir} by mysql, as their surveys found them; empty
     * if it can. A copy holds only mysql's entries; one made by an earlier panel (by root) with an entry of someone
     * else's came from a data folder where someone had put a link, and restoring it was how mysql read any file of the
     * system. In the data folder, entries at the top that are not mysql's stay where they are.
     */
    static String restoreRefusal(String copyDir, Survey copy, String dataDir, Survey data) {
        if (!copy.ok()) return copy.error();
        List<String> notMysqls = new ArrayList<>(copy.skipped());
        notMysqls.addAll(copy.foreign());
        if (!notMysqls.isEmpty())
            return I18n.tr("server.mysql.copyNotMysqls", java.util.Map.of("dir", copyDir, "list", String.join(", ", notMysqls)));
        return copyRefusal(dataDir, data);
    }

    /** The folders given, if they are real folders of root's, made passable by everyone but readable by root only. */
    static Outcome passable(String... folders) {
        for (String f : folders) {
            if (!ownedBy(Path.of(f), "root")) return Outcome.failed(f + " is not a folder of root's");
            Shell.Result r = Shell.run(Duration.ofSeconds(30), "/bin/chmod", "711", f);
            if (!r.success()) return Outcome.failed("cannot make " + f + " passable: " + r.outputTrim());
        }
        return Outcome.OK;
    }

    /**
     * The folder {@code to} made by root for mysql (mysql:mysql 700), then the top entries of {@code dataDir} that are
     * mysql's copied into it by mysql with {@code cp -Rp}: links are copied as links, and a file mysql cannot read
     * stops the copy. {@code to} must not exist, and its parent must be a passable folder of root's.
     */
    static Outcome copy(String dataDir, String to) {
        Path target = Path.of(to);
        Path parent = target.getParent();
        if (parent == null || !ownedBy(parent, "root")) return Outcome.failed("the folder of the copy is not root's: " + parent);
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) return Outcome.failed(to + " already exists");
        if (!ownedBy(Path.of(dataDir), USER)) return Outcome.failed(dataDir + " is not a folder of mysql's");
        Shell.Result made = Shell.run(Duration.ofSeconds(30), "/bin/mkdir", "-m", "700", to);
        if (made.success()) made = Shell.run(Duration.ofSeconds(30), "/usr/sbin/chown", "-h", USER + ":" + USER, to);
        if (!made.success()) return Outcome.failed("cannot make " + to + " for mysql: " + made.outputTrim());
        Shell.Result cp = runAsMysql(LIMIT, "/usr/bin/find", dataDir, "-mindepth", "1", "-maxdepth", "1",
                "-user", USER, "-group", USER, "-exec", "/bin/cp", "-Rp", "{}", to + "/", ";");
        if (cp.timedOut()) return Outcome.failed("the copy did not end within " + LIMIT.toMinutes() + " minutes");
        // find says nothing and exits 0 when a cp fails: the copy is measured by the caller, and what cp wrote is said.
        if (!cp.success() || !cp.outputTrim().isEmpty())
            return Outcome.failed("the copy did not go through: " + firstLines(cp.outputTrim()));
        return Outcome.OK;
    }

    /**
     * The way back's first move: the top entries of {@code dataDir} that are mysql's set aside by mysql in
     * {@code discarded}, made for mysql if missing (in a folder of root's). The copy is then put back with
     * {@link #moveEntries}. No owner is changed afterwards: what mysql moved is what it owned, and a file of someone
     * else's stays that someone's instead of being given to mysql. The caller surveys both folders first.
     */
    static Outcome moveAside(String dataDir, String discarded) {
        Path aside = Path.of(discarded);
        Path parent = aside.getParent();
        if (parent == null || !ownedBy(parent, "root")) return Outcome.failed("the folder of " + discarded + " is not root's");
        if (!Files.isDirectory(aside, LinkOption.NOFOLLOW_LINKS)) {
            Shell.Result made = Shell.run(Duration.ofSeconds(30), "/bin/mkdir", "-m", "700", discarded);
            if (made.success()) made = Shell.run(Duration.ofSeconds(30), "/usr/sbin/chown", "-h", USER + ":" + USER, discarded);
            if (!made.success()) return Outcome.failed("cannot make " + discarded + ": " + made.outputTrim());
        } else if (!ownedBy(aside, USER)) {
            return Outcome.failed(discarded + " is there and is not mysql's");
        }
        Outcome out = moveEntries(dataDir, discarded);
        return out.ok() ? out : Outcome.failed(dataDir + " was not emptied: " + out.error());
    }

    /**
     * The top entries of {@code from} that are mysql's moved into {@code to} by mysql: a rename, or a copy and a
     * deletion across file systems. Failed if one of them is still there afterwards.
     */
    static Outcome moveEntries(String from, String to) {
        Shell.Result mv = runAsMysql(LIMIT, "/usr/bin/find", from, "-mindepth", "1", "-maxdepth", "1",
                "-user", USER, "-group", USER, "-exec", "/bin/mv", "{}", to + "/", ";");
        if (mv.timedOut()) return Outcome.failed("moving did not end within " + LIMIT.toMinutes() + " minutes");
        Shell.Result left = Shell.run(Duration.ofMinutes(5), "/usr/bin/find", from, "-mindepth", "1", "-maxdepth", "1",
                "-user", USER, "-group", USER, "-print");
        if (!left.success()) return Outcome.failed("cannot read " + from + ": " + firstLines(left.outputTrim()));
        if (!left.outputTrim().isEmpty())
            return Outcome.failed("still in " + from + ": " + firstLines(left.outputTrim()) + ". " + firstLines(mv.outputTrim()));
        return Outcome.OK;
    }

    private static boolean ownedBy(Path p, String user) {
        try {
            return Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)
                    && user.equals(Files.getOwner(p, LinkOption.NOFOLLOW_LINKS).getName());
        } catch (Exception e) {
            return false;
        }
    }

    /** At most {@link #NAMES} lines of a text, in one line. */
    static String firstLines(String text) {
        String[] lines = text.split("\n");
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < Math.min(NAMES, lines.length); i++) b.append(i == 0 ? "" : "; ").append(lines[i].strip());
        if (lines.length > NAMES) b.append("; ").append(lines.length - NAMES).append(" more");
        return b.toString();
    }
}
