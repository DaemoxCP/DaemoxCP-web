package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;
import org.json.JSONObject;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * The cron of a site in its user's crontab: the recognition (SiteCron) and the move
 * (CronManagement), with a fake system in place of FreeBSD.
 *
 * What has to be tested here, and that compiling would not tell:
 *  - which site a job belongs to, without taking for a site the panel's jar, which sits in
 *    the same folder, nor a folder whose name resembles the site's;
 *  - the difference between an obstacle and a warning: a command that needs root STOPS the
 *    move (once moved it would fail), while a log the site cannot create does NOT stop it,
 *    because no job of a site must stay under root: it is moved and we say what to fix;
 *  - the refusal hits the jobs that are ADDED, not the ones that were there: turning off an
 *    old misplaced job must remain possible;
 *  - the move: the line arrives identical, the source loses it, and if the destination
 *    refuses, the source goes back to how it was, because a job is not lost along the way.
 *
 * No text of the server is compared here; the test speaks English all the same, so the messages
 * it prints come out in English.
 *
 * Run it from anywhere:
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.SiteCronTest
 */
public class SiteCronTest {

    static int failed = 0;
    static final PrintStream OUT = System.out;

    static void check(String what, boolean ok) {
        OUT.println((ok ? "  OK   " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    /** The crontabs in memory. It can refuse the installation for a single user, like crontab(1). */
    static final class FakeSystem implements CronManagement.OsAccess {
        final Map<String, String> crontab = new TreeMap<>();
        final List<String> log = new ArrayList<>();
        String refuseFor;
        /** When set, reading a crontab fails with these words (a path among them). */
        String broken;
        final List<CronManagement.User> users = List.of(
                new CronManagement.User("root", 0, 0, "/root"),
                new CronManagement.User("www", 80, 80, "/nonexistent"),
                new CronManagement.User("example_com", 1002, 1002, "/home/panel/example.com"),
                new CronManagement.User("another_com", 1003, 1003, "/home/panel/another.com"));

        @Override public synchronized String read(String u) throws IOException {
            if (broken != null) throw new IOException(broken);
            return crontab.get(u);
        }
        @Override public synchronized void install(String u, String t) throws IOException {
            log.add("install:" + u);
            if (u.equals(refuseFor)) throw new IOException("-:1: bad command\nerrors in crontab file, can't install.");
            crontab.put(u, t);
        }
        @Override public synchronized void remove(String u) { log.add("remove:" + u); crontab.remove(u); }
        @Override public synchronized List<String> usersWithCrontab() { return new ArrayList<>(crontab.keySet()); }
        @Override public List<CronManagement.User> users() { return users; }
        @Override public List<String> groups(String u) { return List.of("0"); }
        @Override public String log() { return ""; }
        @Override public Map<String, String> isSystem() { return Map.of(); }
        @Override public Process start(List<String> argv, Map<String, String> env, Path dir) {
            throw new UnsupportedOperationException();
        }
    }

    static FakeSystem f;

    static final String SITE_JOB = "/usr/local/bin/php /home/panel/example.com/public_html/cron.php";
    static final String BAD_LOG = " >> /home/panel/example.com/logs/my.log";

    public static void main(String[] a) throws Exception {
        I18n.setProcessLanguage("en");
        Path versions = Files.createTempDirectory("test-sitecron");
        f = new FakeSystem();
        CronManagement.os = f;
        CronManagement.versionsFolder = versions;
        // The sites that "exist", and their user. No disk, no /etc/passwd.
        SiteCron.sites = Path.of("/home/panel");
        SiteCron.list = () -> List.of("example.com", "another.com", "no-user.com");
        SiteCron.userOf = d -> switch (d) {
            case "example.com" -> Optional.of("example_com");
            case "another.com" -> Optional.of("another_com");
            default -> Optional.empty();
        };
        // Whose crontab may give a job to a site's: root and pietro (a person of the server); the sites' users not (F8).
        SiteCron.trustedSource = o -> o.equals("root") || o.equals("pietro");
        try {
            whichSite();
            wantsRoot();
            siteLogs();
            verdict();
            refusal();
            moving();
            movingAll();
        } finally {
            try (var s = Files.walk(versions)) { s.sorted((x, y) -> y.compareTo(x)).forEach(p -> p.toFile().delete()); }
        }
        OUT.println("\n" + (failed == 0 ? "ALL GREEN" : failed + " CHECKS FAILED"));
        System.exit(failed > 0 ? 1 : 0);
    }

    static void whichSite() {
        OUT.println("\n== Which site a job belongs to ==");
        check("the normal case: php inside public_html", "example.com".equals(SiteCron.siteOf(SITE_JOB)));
        check("a cd into the site and then the command",
                "example.com".equals(SiteCron.siteOf("cd /home/panel/example.com && php cron.php")));
        check("the panel's jar sits in the same folder and is NOT a site",
                SiteCron.siteOf("java -jar /home/panel/daemoxcp-web.jar --web") == null);
        check("a site that does not exist does not count",
                SiteCron.siteOf("php /home/panel/never-seen.com/public_html/x.php") == null);
        check("a folder that resembles the prefix does not count (/home/panels/...)",
                SiteCron.siteOf("ls /home/panels/example.com") == null);
        check("a command that touches no site",
                SiteCron.siteOf("/usr/local/bin/backup.sh --all") == null);
        check("the second site in the line, if the first does not exist",
                "another.com".equals(SiteCron.siteOf("cp /home/panel/missing.com/a /home/panel/another.com/b")));
    }

    static void wantsRoot() {
        OUT.println("\n== Commands that need root ==");
        check("service", "service".equals(SiteCron.privilegedCommand("service php_fpm reload")));
        check("the full path counts like the bare name",
                "service".equals(SiteCron.privilegedCommand("/usr/sbin/service nginx restart")));
        check("an rc.d script, whatever its name",
                SiteCron.privilegedCommand("/usr/local/etc/rc.d/nginx reload") != null);
        check("sudo", "sudo".equals(SiteCron.privilegedCommand("sudo -u www php x.php")));
        check("after && it counts the same", "pkg".equals(SiteCron.privilegedCommand("php x.php && pkg info -q")));
        check("a php of the site does not need root", SiteCron.privilegedCommand(SITE_JOB) == null);
    }

    static void siteLogs() {
        OUT.println("\n== The logs the site can write ==");
        check("cron.log is its own",
                SiteCron.unwritableLog(SITE_JOB + " >> /home/panel/example.com/logs/cron.log", "example.com") == null);
        check("php_errors.log is its own",
                SiteCron.unwritableLog(SITE_JOB + " >> /home/panel/example.com/logs/php_errors.log", "example.com") == null);
        check("another file in logs/ no: the folder is not its own",
                "my.log".equals(SiteCron.unwritableLog(SITE_JOB + BAD_LOG, "example.com")));
        check("tmp/ instead is its own",
                SiteCron.unwritableLog(SITE_JOB + " > /home/panel/example.com/tmp/output.txt", "example.com") == null);
    }

    static void verdict() {
        OUT.println("\n== The verdict ==");
        SiteCron.Verdict v = SiteCron.judge("root", "/usr/local/bin/backup.sh");
        check("a job that touches no site: no verdict", v.site() == null && !v.misplaced());
        v = SiteCron.judge("example_com", SITE_JOB);
        check("in the crontab of its site: in place", "example.com".equals(v.site()) && !v.misplaced());
        v = SiteCron.judge("root", SITE_JOB);
        check("the same job under root: misplaced and movable to example_com",
                v.misplaced() && v.movable() && "example_com".equals(v.siteUser()));
        v = SiteCron.judge("another_com", SITE_JOB);
        check("in the crontab of ANOTHER site: misplaced, but NOT movable (F8: that site's PHP may have written it)",
                v.misplaced() && !v.movable() && SiteCron.UNTRUSTED_SOURCE.equals(v.blocker().code())
                        && "another_com".equals(v.blocker().detail()));
        v = SiteCron.judge("pietro", SITE_JOB);
        check("in a person's crontab: misplaced and movable", v.misplaced() && v.movable() && v.blocker() == null);
        v = SiteCron.judge("www", SITE_JOB);
        check("in a service's crontab (www): not movable either", v.misplaced() && !v.movable()
                && SiteCron.UNTRUSTED_SOURCE.equals(v.blocker().code()));

        OUT.println("  -- the obstacle stops the move --");
        v = SiteCron.judge("root", "service php_fpm reload && " + SITE_JOB);
        check("a command that needs root: misplaced but NOT movable",
                v.misplaced() && !v.movable() && SiteCron.PRIVILEGE.equals(v.blocker().code()));
        v = SiteCron.judge("root", "php /home/panel/no-user.com/public_html/x.php");
        check("site not isolated: there is nowhere to move it, and it says so",
                v.misplaced() && !v.movable() && SiteCron.NOT_ISOLATED.equals(v.blocker().code()));

        OUT.println("  -- the warning does NOT stop it: no job of a site stays under root --");
        v = SiteCron.judge("root", SITE_JOB + BAD_LOG);
        check("it writes to a log that is not its own: it is moved ANYWAY, with the warning",
                v.misplaced() && v.movable() && v.blocker() == null
                        && SiteCron.UNWRITABLE_LOG.equals(v.warning().code())
                        && "my.log".equals(v.warning().detail()));
        v = SiteCron.judge("example_com", SITE_JOB + BAD_LOG);
        check("and the warning applies also where the job already is in the right place: it cannot write there either",
                !v.misplaced() && v.warning() != null && "my.log".equals(v.warning().detail()));
        v = SiteCron.judge("root", "service nginx reload && " + SITE_JOB + BAD_LOG);
        check("obstacle and warning together: the obstacle wins over the move",
                !v.movable() && v.blocker() != null && v.warning() != null);
    }

    static void refusal() {
        OUT.println("\n== The refusal to add a misplaced job ==");
        String empty = "";
        String withSite = "0 3 * * * " + SITE_JOB + "\n";
        check("adding the job of a site to root's crontab: refused",
                CronEdits.newMisplaced("root", empty, withSite) != null);
        check("the same job in the crontab of its site: it passes",
                CronEdits.newMisplaced("example_com", empty, withSite) == null);
        check("a job that touches no site: it passes",
                CronEdits.newMisplaced("root", empty, "0 3 * * * /usr/local/bin/backup.sh\n") == null);
        check("a job that needs root and touches a site: it passes, because it cannot be moved",
                CronEdits.newMisplaced("root", empty, "0 3 * * * service nginx reload && " + SITE_JOB + "\n") == null);
        check("one that writes to a log that is not its own: REFUSED, because it is movable",
                CronEdits.newMisplaced("root", empty, "0 3 * * * " + SITE_JOB + BAD_LOG + "\n") != null);
        // The case the line-by-line comparison got wrong: turning off an old misplaced job.
        String off = Cron.OFF_MARK + "0 3 * * * " + SITE_JOB + "\n";
        check("DISABLING an old misplaced job: allowed (the line changes, the command does not)",
                CronEdits.newMisplaced("root", withSite, off) == null);
        check("enabling it again: allowed", CronEdits.newMisplaced("root", off, withSite) == null);
        check("changing its time: allowed",
                CronEdits.newMisplaced("root", withSite, "30 4 * * * " + SITE_JOB + "\n") == null);
    }

    static void moving() {
        OUT.println("\n== Move ==");
        f.crontab.clear();
        f.refuseFor = null;
        String line = "0 3 * * * " + SITE_JOB;
        f.crontab.put("root", "MAILTO=admin@example.org\n#: The cron of the site\n" + line + "\n0 4 * * * /usr/local/bin/backup.sh\n");
        String before = f.crontab.get("root");
        // Index 1, not 2: Cron.read merges the "#: description" line with the job that follows,
        // so MAILTO is 0, the job with its description is 1, the backup is 2.
        JSONObject r = CronMoves.move("pietro", "root", CronVersions.version(before), 1).body();
        check("done, and it says where it went: " + r.optString("to") + " (site " + r.optString("site") + ")",
                r.optBoolean("success") && "example_com".equals(r.optString("to")) && "example.com".equals(r.optString("site")));
        check("without warnings, because there was nothing to fix", r.optString("warning").isEmpty());
        check("root no longer has that line", !f.crontab.get("root").contains(SITE_JOB));
        check("root still has the rest, identical",
                f.crontab.get("root").contains("MAILTO=admin@example.org") && f.crontab.get("root").contains("/usr/local/bin/backup.sh"));
        check("example_com has the IDENTICAL line, with its description",
                f.crontab.get("example_com").contains(line) && f.crontab.get("example_com").contains("#: The cron of the site"));

        OUT.println("\n== Move a job that writes to a log that is not its own ==");
        f.crontab.clear();
        f.crontab.put("root", "0 3 * * * " + SITE_JOB + BAD_LOG + "\n");
        r = CronMoves.move("pietro", "root", CronVersions.version(f.crontab.get("root")), 0).body();
        check("moved anyway", r.optBoolean("success")
                && f.crontab.get("example_com").contains(SITE_JOB)
                && (f.crontab.get("root") == null || !f.crontab.get("root").contains(SITE_JOB)));
        check("and the warning arrives, with the file name: " + r.optString("warning"),
                r.optString("warning").contains("my.log"));
        check("the warning is also in the message, not only in a separate field",
                r.optString("message").contains("my.log"));

        OUT.println("\n== Move, when the destination refuses ==");
        f.crontab.clear();
        f.crontab.put("root", "0 3 * * * " + SITE_JOB + "\n");
        before = f.crontab.get("root");
        f.refuseFor = "example_com";
        CronManagement.Reply[] refused = new CronManagement.Reply[1];
        String version = CronVersions.version(before);
        String said = logged(() -> refused[0] = CronMoves.move("pietro", "root", version, 0));
        CronManagement.Reply rr = refused[0];
        check("it answers 400", rr.status() == 400);
        check("the line is back in root's crontab: nothing lost", before.equals(f.crontab.get("root")));
        check("example_com has nothing", f.crontab.get("example_com") == null);
        // crontab(1)'s words name a file of its own: the panel's log has them, the page its sentence (r19).
        check("  said in the panel's words, the line put back said too; crontab's own only in the log: " + rr.body().optString("error"),
                rr.body().optString("error").equals(I18n.tr("server.cronJobs.moveFailed", Map.of("user", "example_com"))
                        + " " + I18n.tr("server.cronJobs.moveUndone"))
                && !rr.body().toString().contains("errors in crontab file") && said.contains("errors in crontab file"));
        f.refuseFor = null;

        OUT.println("\n== Move, when the source refuses to let it go ==");
        // With a second job the source is installed again without the line (with none it would be removed).
        f.crontab.clear();
        String two = "0 3 * * * " + SITE_JOB + "\n0 4 * * * /usr/local/bin/backup.sh\n";
        f.crontab.put("root", two);
        String twoVersion = CronVersions.version(two);
        f.refuseFor = "root";
        said = logged(() -> refused[0] = CronMoves.move("pietro", "root", twoVersion, 0));
        rr = refused[0];
        check("400, said in the panel's words, crontab's own only in the log: " + rr.body().optString("error"), rr.status() == 400
                && rr.body().optString("error").equals(I18n.tr("server.cronJobs.rejected"))
                && !rr.body().toString().contains("errors in crontab file") && said.contains("errors in crontab file"));
        check("  both crontabs as they were", two.equals(f.crontab.get("root")) && f.crontab.get("example_com") == null);
        f.refuseFor = null;

        OUT.println("\n== Move, when a crontab cannot be read ==");
        f.broken = "/var/cron/tabs/root: Permission denied";
        said = logged(() -> refused[0] = CronMoves.move("pietro", "root", twoVersion, 0));
        rr = refused[0];
        check("500, said by its kind, the words only in the log: " + rr.body().optString("error"), rr.status() == 500
                && rr.body().optString("error").equals(I18n.tr("server.cronJobs.changeFailed", Map.of("error", "IOException")))
                && !rr.body().toString().contains("Permission denied") && said.contains("Permission denied"));
        said = logged(() -> refused[0] = CronMoves.moveAll("pietro"));
        rr = refused[0];
        check("  Move all too", rr.status() == 500
                && rr.body().optString("error").equals(I18n.tr("server.cronJobs.changeFailed", Map.of("error", "IOException")))
                && !rr.body().toString().contains("Permission denied") && said.contains("Permission denied"));
        f.broken = null;
        check("  nothing changed", two.equals(f.crontab.get("root")) && f.crontab.get("example_com") == null);

        OUT.println("\n== Move, out of another site's crontab (F8) ==");
        f.crontab.clear();
        f.crontab.put("another_com", "0 3 * * * " + SITE_JOB + "\n");
        before = f.crontab.get("another_com");
        rr = CronMoves.move("pietro", "another_com", CronVersions.version(before), 0);
        check("a line naming example.com in another.com's crontab: refused (" + rr.status() + "), both crontabs as they were",
                rr.status() == 400 && before.equals(f.crontab.get("another_com")) && f.crontab.get("example_com") == null);
        JSONObject listed = CronManagement.listOf().body();
        String why = "";
        for (int i = 0; i < listed.getJSONArray("crontab").length(); i++) {
            JSONObject c = listed.getJSONArray("crontab").getJSONObject(i);
            if (c.optString("user").equals("another_com")) why = c.getJSONArray("lines").getJSONObject(0).toString();
        }
        check("  the page says why it stays, and does not count it as one to move: " + why, why.contains("another_com")
                && why.contains("\"misplaced\":true") && why.contains("\"blocker\"") && listed.optInt("toMove") == 0);

        OUT.println("\n== Move, the cases it must refuse ==");
        f.crontab.clear();
        f.crontab.put("root", "0 3 * * * /usr/local/bin/backup.sh\n");
        rr = CronMoves.move("pietro", "root", CronVersions.version(f.crontab.get("root")), 0);
        check("a job that belongs to no site: 400", rr.status() == 400);
        rr = CronMoves.move("pietro", "root", "0".repeat(64), 0);
        check("version that does not match: 409", rr.status() == 409);
        rr = CronMoves.move("pietro", "nosuchuser", CronVersions.version(""), 0);
        check("user that does not exist: 404", rr.status() == 404);
        f.crontab.put("root", "MAILTO=x@y.z\n");
        rr = CronMoves.move("pietro", "root", CronVersions.version(f.crontab.get("root")), 0);
        check("an index that is not a job: 400", rr.status() == 400);
    }

    static void movingAll() {
        OUT.println("\n== Move all ==");
        f.crontab.clear();
        f.refuseFor = null;
        f.crontab.put("root", "0 3 * * * " + SITE_JOB + "\n"
                + "0 4 * * * /usr/local/bin/backup.sh\n"
                + "0 5 * * * php /home/panel/another.com/public_html/cleanup.php\n"
                + "0 6 * * * service nginx reload && php /home/panel/another.com/public_html/x.php\n"
                + "0 7 * * * php /home/panel/another.com/public_html/y.php >> /home/panel/another.com/logs/their.log\n");
        // A line naming example.com in another.com's own crontab: Move all leaves it there (F8).
        String planted = "0 8 * * * php /home/panel/example.com/public_html/planted.php\n";
        f.crontab.put("another_com", planted);
        JSONObject r = CronMoves.moveAll("pietro").body();
        check("it moved three: " + r.optInt("done"), r.optInt("done") == 3);
        check("one of the three has a redirection to change", r.optInt("withWarning") == 1);
        // I do not look for the digit in the message: the singular form says "One" and not "1". The
        // check that holds is on the lines, which carry the warning by file name.
        int withWarning = 0;
        for (int i = 0; i < r.getJSONArray("results").length(); i++)
            if (!r.getJSONArray("results").getJSONObject(i).optString("warning").isEmpty()) withWarning++;
        check("only one result line carries the warning, and the summary is more than the count alone: "
                        + r.optString("message"),
                withWarning == 1 && r.optString("message").length()
                        > r.optString("message").indexOf('.') + 2);
        check("the job of example.com is in its crontab",
                f.crontab.get("example_com") != null && f.crontab.get("example_com").contains(SITE_JOB));
        check("the two of another.com in its own, the one with the log included",
                f.crontab.get("another_com") != null && f.crontab.get("another_com").contains("cleanup.php")
                        && f.crontab.get("another_com").contains("their.log"));
        check("the system backup stays with root", f.crontab.get("root").contains("/usr/local/bin/backup.sh"));
        check("the one that needs root stays with root", f.crontab.get("root").contains("service nginx reload"));
        check("the line naming example.com in another.com's crontab stays there, example.com does not get it (F8)",
                f.crontab.get("another_com").contains("planted.php") && !f.crontab.get("example_com").contains("planted.php"));
        f.crontab.put("another_com", f.crontab.get("another_com").replace(planted, ""));
        JSONObject after = CronManagement.listOf().body();
        check("the list has nothing left to move", after.optInt("toMove") == 0);
        r = CronMoves.moveAll("pietro").body();
        check("running it again moves nothing and ends: idempotent", r.optInt("done") == 0);

        // A move refused within Move all: its line says why, from the refusal's "error".
        f.crontab.clear();
        f.crontab.put("root", "0 3 * * * " + SITE_JOB + "\n");
        f.refuseFor = "example_com";
        r = CronMoves.moveAll("pietro").body();
        f.refuseFor = null;
        JSONObject first = r.getJSONArray("results").length() == 1 ? r.getJSONArray("results").getJSONObject(0) : new JSONObject();
        check("a move refused within Move all: none done, its line not a success and saying why: " + first.optString("message"),
                r.optInt("done") == 0 && !first.optBoolean("success", true) && first.optString("message")
                        .equals(I18n.tr("server.cronJobs.moveFailed", Map.of("user", "example_com")) + " " + I18n.tr("server.cronJobs.moveUndone")));
    }

    /** What CronManagement's log says while `run` runs: words from outside go there, never to the page. */
    static String logged(Runnable run) {
        StringBuilder said = new StringBuilder();
        java.util.logging.Handler h = new java.util.logging.Handler() {
            @Override public void publish(java.util.logging.LogRecord r) {
                said.append(r.getMessage()).append(r.getThrown() == null ? "" : " " + r.getThrown()).append('\n');
            }
            @Override public void flush() {}
            @Override public void close() {}
        };
        CronManagement.LOGGER.addHandler(h);
        try {
            run.run();
        } finally {
            CronManagement.LOGGER.removeHandler(h);
        }
        return said.toString();
    }
}
