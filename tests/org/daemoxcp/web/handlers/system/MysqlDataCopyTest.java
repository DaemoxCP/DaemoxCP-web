package org.daemoxcp.web.handlers.system;

import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.util.Shell;
import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * MySQL's data folder copied and moved by the user mysql, never by root (#283). mysql owns every entry of its data
 * folder, so it can put there a hard link to any file of the same file system, or a symbolic link: root that copied
 * the folder by those names copied the files they pointed to, and the way back to 8.0 gave every restored file to
 * mysql. Here mysql plants the links an attacker that has taken MySQL over would plant, and the check is always the
 * same: a file only root reads never becomes readable by mysql, and never lands in a copy.
 *
 * <ol>
 *   <li>Pure: the command line as mysql, the refusals of the copy and of the way back.</li>
 *   <li>On the VM, as root, in a folder under /var/tmp (MySQL itself is not touched): a survey of a data folder (a
 *       root-owned lost+found left out without reading inside it), the attack at the top of the folder (left out of
 *       the copy), the attack deeper (the copy refused), the way back (only mysql's entries moved, nothing given to
 *       mysql), a copy made the old way by root (refused).</li>
 *   <li>The sources: the upgrade and the way back use only these steps, cp and mv run only as mysql.</li>
 * </ol>
 *
 * Run it as root on the VM from an empty directory with "database/" inside and src/ linked:
 *   java -cp tests:daemoxcp-web.jar org.daemoxcp.web.handlers.system.MysqlDataCopyTest
 */
public class MysqlDataCopyTest {

    static int failures = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failures++;
    }

    public static void main(String[] args) throws Exception {
        I18n.setCurrent("en");
        pure();
        onTheVm();
        sources();
        System.out.println(failures == 0 ? "\nALL OK" : "\n" + failures + " CHECKS FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    static MysqlDataCopy.Survey survey(List<String> skipped, List<String> foreign) {
        return new MysqlDataCopy.Survey(skipped, foreign, 3, 14, "");
    }

    static void pure() {
        System.out.println("== 1. Pure ==");
        check("cp as mysql: chroot with the user, its group and only that group, no shell",
                MysqlDataCopy.asMysql("/bin/cp", "-Rp", "a", "b").equals(List.of("/usr/sbin/chroot", "-u", "mysql",
                        "-g", "mysql", "-G", "mysql", "/", "/bin/cp", "-Rp", "a", "b")));
        String foreign = MysqlDataCopy.copyRefusal("/var/db/mysql", survey(List.of(), List.of("/var/db/mysql/db1/x")));
        check("a file of someone else's deeper inside: the copy refused, and named: " + foreign,
                foreign.contains("/var/db/mysql/db1/x") && foreign.contains("not mysql's"));
        check("  one at the top only: the copy goes on (it is left out)",
                MysqlDataCopy.copyRefusal("/var/db/mysql", survey(List.of("/var/db/mysql/lost+found"), List.of())).isEmpty());
        check("  a folder that could not be read: its error",
                MysqlDataCopy.copyRefusal("/d", new MysqlDataCopy.Survey(List.of(), List.of(), 0, 0, "cannot read /d")).equals("cannot read /d"));
        String old = MysqlDataCopy.restoreRefusal("/c/datadir", survey(List.of("/c/datadir/stolen"), List.of()),
                "/var/db/mysql", survey(List.of(), List.of()));
        check("a copy with an entry of someone else's at the top: not restored: " + old,
                old.contains("/c/datadir/stolen") && old.contains("earlier version"));
        check("  one deeper in the copy: not restored either", !MysqlDataCopy.restoreRefusal("/c/datadir",
                survey(List.of(), List.of("/c/datadir/db1/x")), "/var/db/mysql", survey(List.of(), List.of())).isEmpty());
        check("  a clean copy and a data folder with a file of someone else's deeper inside: not restored",
                MysqlDataCopy.restoreRefusal("/c/datadir", survey(List.of(), List.of()), "/var/db/mysql",
                        survey(List.of(), List.of("/var/db/mysql/db1/x"))).contains("/var/db/mysql/db1/x"));
        check("  a clean copy, the data folder with a root lost+found at the top: restored",
                MysqlDataCopy.restoreRefusal("/c/datadir", survey(List.of(), List.of()), "/var/db/mysql",
                        survey(List.of("/var/db/mysql/lost+found"), List.of())).isEmpty());

        System.out.println("  -- counts not read: -1, never 0 (DaemoxCP Mail's pull request 354)");
        check("a count as a command writes it, spaces around: read (wc -l, mysql -N)",
                SystemMysql84.count("       3\n") == 3 && SystemMysql84.count("0") == 0);
        check("  nothing, an error, a word, a number with a unit: -1, never 0 or the error's digits",
                SystemMysql84.count("") == -1 && SystemMysql84.count(null) == -1 && SystemMysql84.count("ERROR 2002 (HY000)") == -1
                        && SystemMysql84.count("three") == -1 && SystemMysql84.count("12 MB") == -1);
        check("  said in the job's log as \"-\" when not read", SystemMysql84.shown(-1).equals("-") && SystemMysql84.shown(0).equals("0"));
        String copy = "/var/db/panel-mysql84/20261218-010101";
        Mysql84Upgrade.Inventory same = Mysql84Upgrade.inventory(5, 10, 5, 10, copy);
        check("the inventory the same after the move: intact (" + same.line().strip() + ")",
                same.ok() && same.line().contains(I18n.tr("server.w.my84.inventoryOk")));
        Mysql84Upgrade.Inventory fewer = Mysql84Upgrade.inventory(5, 10, 5, 9, copy);
        check("  a table fewer: the alarm, the copy named", !fewer.ok() && fewer.line().contains(copy)
                && fewer.line().equals(I18n.tr("server.w.runMysql84UpgradeJob.28", java.util.Map.of("backupDir", copy))));
        Mysql84Upgrade.Inventory notBefore = Mysql84Upgrade.inventory(-1, -1, 5, 10, copy);
        check("  the count before not read: not compared, never \"intact\" (" + notBefore.line().strip() + ")",
                notBefore.ok() && notBefore.line().contains(I18n.tr("server.w.my84.inventoryNotCompared"))
                        && !notBefore.line().contains(I18n.tr("server.w.my84.inventoryOk")));
        Mysql84Upgrade.Inventory notAfter = Mysql84Upgrade.inventory(5, 10, -1, -1, copy);
        check("  the count after not read: the alarm, the copy named, never \"intact\"",
                !notAfter.ok() && notAfter.line().contains(copy) && notAfter.line().contains(tr("server.w.my84.inventoryAfterNotRead", copy)));
        check("  no application tables, read (0), is a count: intact", Mysql84Upgrade.inventory(4, 0, 4, 0, copy).ok()
                && Mysql84Upgrade.inventory(4, 0, 4, 0, copy).line().contains(I18n.tr("server.w.my84.inventoryOk")));
    }

    /** The alarm's text with the copy's folder, up to it (the rest is the same). */
    static String tr(String key, String dir) {
        String whole = I18n.tr(key, java.util.Map.of("dir", dir));
        return whole.substring(0, whole.indexOf(dir) + dir.length());
    }

    /** A copy of the data folder as the move makes it, under {@code root}: three files of 5 bytes, its packages list. */
    static Path copyFolder(Path root, String id, String manifest) throws Exception {
        Path dir = root.resolve(id), data = dir.resolve("datadir");
        Files.createDirectories(data.resolve("db1"));
        for (String f : List.of("ibdata1", "db1/t1.ibd", "db1/t2.ibd")) Files.writeString(data.resolve(f), "12345");
        Files.writeString(dir.resolve("packages.txt"), "mysql80-server-8.0.40\nmysql80-client-8.0.40\n");
        Files.createDirectory(dir.resolve("pkg"));
        Files.writeString(dir.resolve("pkg/mysql80-server-8.0.40.pkg"), "x");
        if (manifest != null) Files.writeString(dir.resolve("manifest.txt"), manifest);
        return dir;
    }

    /** Whether {@code r} throws an IllegalStateException whose text holds {@code part}. */
    static boolean refused(Runnable r, String part) {
        try {
            r.run();
            return false;
        } catch (IllegalStateException e) {
            return e.getMessage() != null && e.getMessage().contains(part);
        }
    }

    /** The copies and the way back on folders made here: what cannot be read is refused or said, never 0. */
    static void copiesNotRead(Path t) throws Exception {
        System.out.println("  -- the copies' counts not read: said or refused, never 0");
        Path missing = t.resolve("not-there");
        check("a folder that is not there: -1 files and -1 bytes, never 0",
                Mysql84Preflight.countFiles(missing.toString()) == -1 && Mysql84Preflight.logicalBytes(missing.toString()) == -1);
        Path root = t.resolve("copies");
        Files.createDirectory(root);
        Path good = copyFolder(root, "20261218-040404", "3\n15\n/var/db/mysql\n");
        Path damaged = copyFolder(root, "20261218-030303", "three\nfifteen\n/var/db/mysql\n");
        Path wrong = copyFolder(root, "20261218-020202", "4\n20\n/var/db/mysql\n");
        Path old = copyFolder(root, "20261218-010101", null);
        JSONObject list = Mysql84Backups.mysql84Backups(root.toString());
        JSONArray b = list.getJSONArray("backups");
        check("the copies listed, most recent first (" + b.length() + ")", b.length() == 4
                && b.getJSONObject(0).getString("id").equals("20261218-040404") && b.getJSONObject(3).getString("id").equals("20261218-010101"));
        JSONObject g = b.getJSONObject(0), d = b.getJSONObject(1), w = b.getJSONObject(2);
        check("  the complete one: usable, verified, its size a number (" + g.getString("state") + ")",
                g.getBoolean("usable") && g.getString("state").contains("3") && g.get("sizeMb") instanceof Number && g.getInt("pkgFiles") == 1);
        check("  a fingerprint that cannot be read: not usable, and said so (" + d.getString("state") + ")",
                !d.getBoolean("usable") && d.getString("state").equals(I18n.tr("server.w.my84.fingerprintNotRead")));
        check("  one that does not match: not usable (" + w.getString("state") + ")",
                !w.getBoolean("usable") && w.getString("state").contains("4") && w.getString("state").contains("20"));
        long[] ok = Mysql84Backups.verifiedCopy(good.toString());
        check("the way back measures the complete copy: verified against its fingerprint",
                ok[0] == 3 && ok[1] == 15 && ok[2] == 1);
        long[] none = Mysql84Backups.verifiedCopy(old.toString());
        check("  a copy of an earlier panel, no fingerprint: measured, said unverified", none[0] == 3 && none[1] == 15 && none[2] == 0);
        check("  a fingerprint that cannot be read: refused, never restored unverified",
                refused(() -> Mysql84Backups.verifiedCopy(damaged.toString()), "fingerprint (manifest.txt) could not be read"));
        check("  a copy that does not match: refused", refused(() -> Mysql84Backups.verifiedCopy(wrong.toString()), "does not match"));
        Path empty = root.resolve("20261218-000000");
        Files.createDirectory(empty);
        Files.writeString(empty.resolve("manifest.txt"), "garbage\n");
        check("  a copy whose data cannot be measured: refused (until 18/12/2026, 0 files against a fingerprint read as 0)",
                refused(() -> Mysql84Backups.verifiedCopy(empty.toString()), "could not be read to measure it"));
    }

    static Shell.Result asMysql(String... cmd) {
        return Shell.run(Duration.ofSeconds(60), MysqlDataCopy.asMysql(cmd).toArray(new String[0]));
    }

    static Shell.Result asRoot(String... cmd) {
        return Shell.run(Duration.ofSeconds(60), cmd);
    }

    /** Whether a regular file under dir (links not followed) holds the text: read by root. */
    static boolean holds(Path dir, String text) throws Exception {
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) return false;
        try (Stream<Path> s = Files.walk(dir)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) && Files.readString(p).contains(text)) return true;
            }
        }
        return false;
    }

    /** Whether mysql can read the text anywhere under dir. */
    static boolean mysqlReads(Path dir, String text) {
        return asMysql("/usr/bin/grep", "-r", "-l", "-s", text, dir.toString()).exitCode() == 0;
    }

    /** Whether every entry under dir (dir included, links not followed) is mysql's. */
    static boolean allMysqls(Path dir) throws Exception {
        try (Stream<Path> s = Files.walk(dir)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                if (!"mysql".equals(Files.getOwner(p, LinkOption.NOFOLLOW_LINKS).getName())) return false;
            }
        }
        return true;
    }

    static void onTheVm() throws Exception {
        System.out.println("\n== 2. On the VM ==");
        if (!"root".equals(System.getProperty("user.name")) || !asRoot("/usr/bin/id", "mysql").success()) {
            System.out.println("  (not root on a server with the user mysql: checked on the VM)");
            return;
        }
        String secretText = "SECRET-" + UUID.randomUUID();
        Path t = Files.createTempDirectory(Path.of("/var/tmp"), "mdc.");
        try {
            Files.setPosixFilePermissions(t, PosixFilePermissions.fromString("rwx--x--x"));
            Path secret = t.resolve("secret");
            Files.writeString(secret, secretText + "\n");
            Files.setPosixFilePermissions(secret, PosixFilePermissions.fromString("rw-------"));
            Path data = t.resolve("data");
            Files.createDirectory(data);
            check("a data folder of mysql's made for the test", asRoot("/usr/sbin/chown", "mysql:mysql", data.toString()).success()
                    && asRoot("/bin/chmod", "750", data.toString()).success());
            check("  its files written by mysql", asMysql("/bin/sh", "-c", "mkdir \"$0\"/db1 && printf ibdata1 > \"$0\"/ibdata1"
                    + " && printf table > \"$0\"/db1/t1.ibd && printf log > \"$0\"/binlog.000001", data.toString()).success());

            System.out.println("  -- a survey");
            MysqlDataCopy.Survey s = MysqlDataCopy.survey(data.toString());
            check("three files, 7 + 5 + 3 bytes, nothing of someone else's: " + s, s.ok() && s.files() == 3
                    && s.bytes() == 15 && s.skipped().isEmpty() && s.foreign().isEmpty());
            Path lostFound = data.resolve("lost+found");
            Files.createDirectory(lostFound);
            Files.writeString(lostFound.resolve("x"), "root's");
            s = MysqlDataCopy.survey(data.toString());
            check("a root lost+found at the top: left out, and what is inside it not listed: " + s,
                    s.ok() && s.skipped().equals(List.of(lostFound.toString())) && s.foreign().isEmpty() && s.files() == 3);
            check("  a folder that is not mysql's: not surveyed", !MysqlDataCopy.survey(t.toString()).ok());

            System.out.println("  -- the attack at the top of the folder");
            String hardlinks = asRoot("/sbin/sysctl", "-n", "security.bsd.hardlink_check_uid").outputTrim();
            Path stolen = data.resolve("stolen");
            boolean byMysql = asMysql("/bin/ln", secret.toString(), stolen.toString()).success();
            if (!byMysql) asRoot("/bin/ln", secret.toString(), stolen.toString());
            check("a hard link to a file only root reads put at the top (by mysql: " + byMysql
                    + ", security.bsd.hardlink_check_uid=" + hardlinks + ")", Files.exists(stolen, LinkOption.NOFOLLOW_LINKS));
            check("  and a symbolic link to it, by mysql", asMysql("/bin/ln", "-s", secret.toString(), data.resolve("sym").toString()).success());
            check("  mysql cannot read it through either", !mysqlReads(data, secretText));
            s = MysqlDataCopy.survey(data.toString());
            check("the survey leaves the hard link out (it is root's file), nothing deeper: " + s,
                    s.skipped().contains(stolen.toString()) && s.foreign().isEmpty() && s.files() == 3);
            check("  the copy is not refused for it", MysqlDataCopy.copyRefusal(data.toString(), s).isEmpty());
            Path b1 = t.resolve("b1");
            Files.createDirectory(b1);
            MysqlDataCopy.Outcome passable = MysqlDataCopy.passable(t.toString(), b1.toString());
            check("the copy's folders made passable", passable.ok());
            check("  a folder that is not root's: not changed", !MysqlDataCopy.passable(data.toString()).ok());
            Path c1 = b1.resolve("datadir");
            MysqlDataCopy.Outcome copied = MysqlDataCopy.copy(data.toString(), c1.toString());
            check("the copy by mysql goes through: " + copied, copied.ok());
            check("  the file only root reads is nowhere in it", !holds(b1, secretText));
            check("  neither the hard link nor lost+found are in it", !Files.exists(c1.resolve("stolen"), LinkOption.NOFOLLOW_LINKS)
                    && !Files.exists(c1.resolve("lost+found"), LinkOption.NOFOLLOW_LINKS));
            check("  the symbolic link is copied as a link", Files.isSymbolicLink(c1.resolve("sym")));
            check("  everything in it is mysql's", allMysqls(c1));
            MysqlDataCopy.Survey sc = MysqlDataCopy.survey(c1.toString());
            check("  the same three files and bytes as the data folder: " + sc,
                    sc.files() == 3 && sc.bytes() == 15 && sc.skipped().isEmpty() && sc.foreign().isEmpty());
            check("  the same as Mysql84Preflight counts them (the copies' manifest)",
                    Mysql84Preflight.countFiles(c1.toString()) == 3 && Mysql84Preflight.logicalBytes(c1.toString()) == 15);
            check("  a second copy over it: refused", !MysqlDataCopy.copy(data.toString(), c1.toString()).ok());

            System.out.println("  -- the attack deeper inside");
            Path deep = data.resolve("db1").resolve("stolen2");
            if (!asMysql("/bin/ln", secret.toString(), deep.toString()).success()) asRoot("/bin/ln", secret.toString(), deep.toString());
            s = MysqlDataCopy.survey(data.toString());
            check("a hard link deeper inside: said by the survey: " + s.foreign(), s.foreign().equals(List.of(deep.toString())));
            String refusal = MysqlDataCopy.copyRefusal(data.toString(), s);
            check("  the copy refused before MySQL is stopped: " + refusal, refusal.contains(deep.toString()));
            Path b2 = t.resolve("b2");
            Files.createDirectory(b2);
            MysqlDataCopy.passable(b2.toString());
            MysqlDataCopy.Outcome deepCopy = MysqlDataCopy.copy(data.toString(), b2.resolve("datadir").toString());
            check("  a copy made anyway fails, as mysql cannot read it: " + deepCopy.error(), !deepCopy.ok());
            check("  and the file only root reads is not in it", !holds(b2, secretText));
            Files.delete(deep);

            System.out.println("  -- the way back");
            Path discarded = t.resolve("data.84-discarded-test");
            MysqlDataCopy.Outcome aside = MysqlDataCopy.moveAside(data.toString(), discarded.toString());
            check("the data set aside by mysql: " + aside, aside.ok());
            check("  everything of mysql's moved, the root entries left where they are",
                    Files.exists(discarded.resolve("ibdata1")) && Files.isDirectory(discarded.resolve("db1"))
                            && Files.isSymbolicLink(discarded.resolve("sym")) && !Files.exists(data.resolve("ibdata1"))
                            && Files.exists(stolen, LinkOption.NOFOLLOW_LINKS) && Files.isDirectory(lostFound));
            check("  the folder set aside is mysql's", allMysqls(discarded));
            MysqlDataCopy.Outcome back = MysqlDataCopy.moveEntries(c1.toString(), data.toString());
            check("the copy put back by mysql: " + back, back.ok());
            try (Stream<Path> left = Files.list(c1)) {
                check("  the copy's folder is empty", left.findAny().isEmpty());
            }
            check("  the data back: ibdata1, db1/t1.ibd", Files.exists(data.resolve("ibdata1")) && Files.exists(data.resolve("db1/t1.ibd")));
            check("  the file only root reads is still root's and 600, not given to mysql",
                    "root".equals(Files.getOwner(stolen, LinkOption.NOFOLLOW_LINKS).getName())
                            && PosixFilePermissions.toString(Files.getPosixFilePermissions(stolen, LinkOption.NOFOLLOW_LINKS)).equals("rw-------"));
            check("  mysql reads it nowhere", !mysqlReads(data, secretText) && !mysqlReads(discarded, secretText));

            System.out.println("  -- a copy made the old way, by root");
            Path b3 = t.resolve("b3");
            Files.createDirectory(b3);
            Path c3 = b3.resolve("datadir");
            check("cp -Rp as root, as the panel did until #283", asRoot("/bin/cp", "-Rp", data.toString(), c3.toString()).success());
            check("  it holds the file only root reads (what the panel used to keep)", holds(b3, secretText));
            String oldRefusal = MysqlDataCopy.restoreRefusal(c3.toString(), MysqlDataCopy.survey(c3.toString()),
                    data.toString(), MysqlDataCopy.survey(data.toString()));
            check("  not restored, the entry named: " + oldRefusal, oldRefusal.contains(c3.resolve("stolen").toString()));
            Path elsewhere = t.resolve("elsewhere");
            Files.createDirectory(elsewhere);
            asRoot("/usr/sbin/chown", "mysql:mysql", elsewhere.toString());
            MysqlDataCopy.passable(b3.toString());
            MysqlDataCopy.moveEntries(c3.toString(), elsewhere.toString());
            check("  moved anyway, only mysql's entries go: mysql reads it nowhere",
                    Files.exists(c3.resolve("stolen"), LinkOption.NOFOLLOW_LINKS) && !mysqlReads(elsewhere, secretText));
            copiesNotRead(t);
        } finally {
            asRoot("/bin/rm", "-rf", t.toString());
        }
    }

    static void sources() throws Exception {
        System.out.println("\n== 3. The sources ==");
        String up = Files.readString(Path.of("src/main/java/org/daemoxcp/web/handlers/system/Mysql84Upgrade.java"));
        int refused = up.indexOf("MysqlDataCopy.copyRefusal("), stop = up.indexOf("service mysql-server stop");
        check("the upgrade: the copy refused before MySQL is stopped", refused > 0 && stop > refused);
        int passable = up.indexOf("MysqlDataCopy.passable("), copy = up.indexOf("MysqlDataCopy.copy(");
        check("  the copy by MysqlDataCopy, after making its folders passable, never cp by root",
                passable > 0 && copy > passable && !up.contains("cp -Rp"));
        String back = Files.readString(Path.of("src/main/java/org/daemoxcp/web/handlers/system/Mysql84Backups.java"));
        int backRefused = back.indexOf("MysqlDataCopy.restoreRefusal("), backStop = back.indexOf("service mysql-server stop");
        check("the way back: refused before MySQL is stopped", backRefused > 0 && backStop > backRefused);
        check("  the moves by MysqlDataCopy, no mv by root", back.contains("MysqlDataCopy.moveAside(")
                && back.contains("MysqlDataCopy.moveEntries(") && !back.contains("-exec mv"));
        check("  no owner given to the restored data (SafeTree, chown)", !back.contains("SafeTree") && !back.contains("chown"));
        String own = Files.readString(Path.of("src/main/java/org/daemoxcp/web/handlers/system/MysqlDataCopy.java"));
        boolean onlyAsMysql = true;
        for (String line : own.split("\n")) {
            if ((line.contains("\"/bin/cp\"") || line.contains("\"/bin/mv\"")) && !line.contains("runAsMysql(")
                    && !line.contains("\"-exec\", \"/bin/")) onlyAsMysql = false;
        }
        check("MysqlDataCopy runs cp and mv only as mysql", onlyAsMysql && own.contains("runAsMysql(LIMIT, \"/usr/bin/find\", dataDir"));
        // Found by the live move on the VM (18/12/2026): every service of the list had to run at the end, and on a server
        // with PHP only in its jails and no Kafka the move, all right, ended in an error.
        int recorded = up.indexOf("runningBefore.add(s)");
        check("the move's last step: the services running before are recorded before MySQL is stopped",
                recorded > 0 && stop > recorded);
        check("  a service down at the end is a problem only if it ran before",
                up.contains("if (!running && before) alarm = true;") && !up.contains("if (!running) alarm = true;"));
        int backRecorded = back.indexOf("runningBefore.add(s)");
        check("  the way back tells them apart too, read before MySQL is stopped",
                backRecorded > 0 && backStop > backRecorded && back.contains("runningBefore.contains(s) ? I18n.tr(\"server.w.runMysql84UpgradeJob.33\")"));
    }
}
