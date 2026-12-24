package org.daemoxcp.web.system;

import org.json.JSONObject;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * The nightly check of the sites' permissions (SitePermissionCheck, 23/12/2026):
 *
 *  1. when it runs: once a night by the server's clock, the nights the clock moves included;
 *  2. it only takes away: no mode gets a bit it did not have, whatever it is (all 4096 of them);
 *  3. what the page and the report say of it;
 *  4. as root on FreeBSD: a real site's folders with files open to everybody, closed further, with another name, behind a
 *     link, set-user-id: what must be closed is, the rest is as it was, owners included, and a second night finds nothing.
 *     The site's files in another group stay readable by the web server; another user's files by the site.
 *
 * From a folder that links src/:
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.SitePermissionCheckTest
 */
public class SitePermissionCheckTest {

    private static int failures = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failures++;
    }

    static String mode(Path p) throws Exception {
        return Integer.toOctalString((Integer) Files.getAttribute(p, "unix:mode", LinkOption.NOFOLLOW_LINKS) & 07777) + " "
                + Files.getAttribute(p, "unix:uid", LinkOption.NOFOLLOW_LINKS);
    }

    static final int SITE = 65534, WWW = 80;

    static String all(Path p) throws Exception {
        return mode(p) + ":" + Files.getAttribute(p, "unix:gid", LinkOption.NOFOLLOW_LINKS);
    }

    static Path given(Path p, int uid, int gid) throws Exception {
        Files.setAttribute(p, "unix:uid", uid, LinkOption.NOFOLLOW_LINKS);
        Files.setAttribute(p, "unix:gid", gid, LinkOption.NOFOLLOW_LINKS);
        return p;
    }

    static Path file(Path p, String mode) throws Exception {
        Files.writeString(p, "x");
        Files.setAttribute(p, "unix:mode", Integer.parseInt(mode, 8));
        return p;
    }

    public static void main(String[] args) throws Exception {
        System.out.println("== When ==");
        ZoneId rome = ZoneId.of("Europe/Rome");
        ZonedDateTime evening = ZonedDateTime.of(2026, 12, 23, 18, 0, 0, 0, rome);
        check("from 18:00: at 4:20, in 10 h 20 min", SitePermissionCheck.untilNext(evening).equals(Duration.ofMinutes(620)));
        check("from 4:20 exactly: tomorrow, never at once", SitePermissionCheck.untilNext(evening.withHour(4).withMinute(20)).equals(Duration.ofHours(24)));
        check("from 4:19: in a minute", SitePermissionCheck.untilNext(evening.withHour(4).withMinute(19)).equals(Duration.ofMinutes(1)));
        for (String day : List.of("2027-03-27", "2027-10-30")) {
            ZonedDateTime from = ZonedDateTime.of(java.time.LocalDate.parse(day), java.time.LocalTime.of(12, 0), rome);
            Duration d = SitePermissionCheck.untilNext(from);
            check("the night the clock moves after " + day + ": still 4:20 (" + d + ")", from.plus(d).toLocalTime().equals(SitePermissionCheck.AT));
        }

        System.out.println("\n== It only takes away ==");
        for (Map.Entry<String, Integer> e : SitePermissionCheck.MOST.entrySet()) {
            boolean never = true, closed = true, kept = true;
            SafeTree.Mode m = SafeTree.Mode.atMost(e.getValue());
            for (int mode = 0; mode < 010000; mode++)
                for (boolean folder : new boolean[]{true, false}) {
                    int now = m.apply(mode, folder);
                    never &= (now & ~mode) == 0;
                    closed &= (now & ~e.getValue()) == 0;
                    kept &= now == (mode & e.getValue());
                }
            check(e.getKey() + " (" + Integer.toOctalString(e.getValue()) + "): of 4096 modes none gets a bit it did not have", never);
            check("  nothing for the others, no writing by the group, no set-user-id, set-group-id or sticky left; the rest as it was", closed && kept);
        }

        System.out.println("\n== What is said ==");
        check("a line without the owners", SitePermissionCheck.named("/home/panel/a.test/public_html/a: b/c.php: 1001:80 666 -> 1001:80 640", "/home/panel/a.test/")
                .equals("public_html/a: b/c.php: 666 -> 640"));
        Instant now = Instant.parse("2026-12-23T18:00:00Z");
        JSONObject state = new JSONObject().put("checkedAt", "2026-12-23T03:20:00Z").put("sites", new JSONObject()
                .put("a.test", new JSONObject().put("closed", 5)).put("b.test", new JSONObject().put("closed", 3).put("writable", 2)));
        check("the report: only what others could write (" + SitePermissionCheck.openToWrite(state, now) + ")", SitePermissionCheck.openToWrite(state, now).equals(Map.of("b.test", 2)));
        check("  nothing from a check of three days ago", SitePermissionCheck.openToWrite(state, now.plus(Duration.ofDays(3))).isEmpty());
        check("  nothing without a check, or from something that is not one", SitePermissionCheck.openToWrite(null, now).isEmpty()
                && SitePermissionCheck.openToWrite(new JSONObject().put("sites", new JSONObject()).put("checkedAt", "x"), now).isEmpty());

        if (System.getProperty("os.name").equals("FreeBSD") && "root".equals(System.getProperty("user.name"))) real();
        else System.out.println("\n  SKIPPED the real folders (root on FreeBSD only)");
        System.out.println(failures == 0 ? "\nALL OK" : "\n" + failures + " CHECKS FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    static void real() throws Exception {
        System.out.println("\n== Real folders ==");
        Path base = Files.createTempDirectory(Path.of("/var/tmp"), "site-permission-check");
        Path before = VirtualHost.sites;
        VirtualHost.sites = base;
        try {
            Files.setPosixFilePermissions(base, PosixFilePermissions.fromString("rwxr-xr-x"));
            Path outside = file(base.resolve("roots-file"), "666");
            Path html = Files.createDirectories(base.resolve("a.test/public_html/uploads"));
            Files.setAttribute(html, "unix:mode", 0777);
            Path tmp = Files.createDirectory(base.resolve("a.test/tmp"));
            Files.setAttribute(tmp, "unix:mode", 0755);
            Path logs = Files.createDirectory(base.resolve("a.test/logs"));
            Path wide = file(html.resolve("all.php"), "666"), usual = file(html.resolve("usual.php"), "644"), closed = file(html.resolve("closed.php"), "600"),
                    run = file(html.resolve("run.sh"), "4755"), right = file(html.resolve("right.php"), "640"), log = file(logs.resolve("access.log"), "644"),
                    session = file(tmp.resolve("sess_1"), "644");
            // The site's folders and files as the panel makes them: its user's, in the web server's group.
            for (Path p : List.of(base.resolve("a.test/public_html"), html, tmp, wide, usual, closed, run, right, session)) given(p, SITE, WWW);
            Files.setAttribute(run, "unix:mode", 04755);
            // Unpacked by the site's PHP with a group of its own; and what a person put there as root.
            Path own = given(file(html.resolve("own-group.css"), "644"), SITE, SITE), ownDir = given(Files.createDirectory(html.resolve("own-group")), SITE, SITE),
                    ownClosed = given(file(html.resolve("own-secret.php"), "640"), SITE, SITE), ownWide = given(file(html.resolve("own-wide.php"), "666"), SITE, SITE),
                    roots = given(file(html.resolve("roots.php"), "644"), 0, 0), rootsWide = given(file(html.resolve("roots-wide.php"), "666"), 0, 0);
            Files.setAttribute(ownDir, "unix:mode", 0755);
            Files.createLink(html.resolve("other-name.php"), outside);
            Files.createSymbolicLink(html.resolve("link.php"), outside);
            Files.createSymbolicLink(base.resolve("a.test/errors"), base);

            JSONObject r = SitePermissionCheck.one("a.test", SITE);
            System.out.println("     " + r);
            check("0666 -> 0640, its owner the same (" + mode(wide) + ")", all(wide).equals("640 65534:80"));
            check("0644 -> 0640 (" + mode(usual) + "), 4755 -> 0750 (" + mode(run) + "), the folder 0777 -> 0750 (" + mode(html) + ")",
                    mode(usual).startsWith("640 ") && mode(run).startsWith("750 ") && mode(html).startsWith("750 "));
            check("closed further than usual: as it was (" + mode(closed) + ")", mode(closed).startsWith("600 "));
            check("already right: as it was, not counted", mode(right).startsWith("640 "));
            check("tmp/ and what is in it: the site's alone (" + mode(tmp) + ", " + mode(session) + ")", mode(tmp).startsWith("700 ") && mode(session).startsWith("600 "));
            check("logs/: not this check's (" + mode(log) + ")", mode(log).startsWith("644 "));
            check("the file of root's behind another name and behind links: untouched (" + mode(outside) + ")", mode(outside).equals("666 0"));
            check("the site's in a group of its own, read by the web server as one of the others: to its group with what others could read ("
                            + all(own) + ", the folder " + all(ownDir) + ", writable by all " + all(ownWide) + ")",
                    all(own).equals("640 65534:80") && all(ownDir).equals("750 65534:80") && all(ownWide).equals("640 65534:80"));
            check("  one that others could not read: not given to anybody (" + all(ownClosed) + ")", all(ownClosed).equals("640 65534:65534"));
            check("of root's: the site still reads it, its owner as it was (" + all(roots) + "); nobody else writes it any more (" + all(rootsWide) + ")",
                    all(roots).equals("644 0:0") && all(rootsWide).equals("644 0:0"));
            // uploads (0777), all.php, usual.php, run.sh, public_html itself (0755), tmp, sess_1; own-group.css, own-group,
            // own-wide.php, roots-wide.php
            check("counted: 11 closed, 4 of them others could write, 1 with another name, 2 of another user", r.optInt("closed") == 11 && r.optInt("writable") == 4
                    && r.optInt("otherNames") == 1 && r.optInt("notTheirs") == 2);
            check("named from the site's folder: " + r.optJSONArray("some"), r.getJSONArray("some").toList().contains("public_html/uploads/all.php: 666 -> 640"));
            JSONObject again = SitePermissionCheck.one("a.test", SITE);
            check("a second night: nothing to close (" + again + ")", again.optInt("closed") == 0 && !again.has("some"));
        } finally {
            VirtualHost.sites = before;
            try (Stream<Path> s = Files.walk(base)) { s.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete()); }
        }
    }
}
