package org.daemoxcp.web.system;

import org.json.JSONArray;
import org.json.JSONObject;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.db.DatabaseManager;
import org.daemoxcp.web.webserver.WebSessions;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.daemoxcp.web.handlers.system.CronApi;
import org.daemoxcp.web.webserver.SimplePage;

/**
 * The Cron page from the server side (CronManagement), with a fake system instead of FreeBSD:
 * crontab in memory, users, cron log; "Run now" really launches /bin/sh, without chroot.
 *
 * It checks that every change respects the version that was read (409 otherwise), that what
 * arrives from the page goes through a whitelist, that the untouched lines stay identical byte
 * for byte, that when crontab refuses everything is left as it was, that the previous versions
 * are 20 and can be put back, and that "Run now" prepares the job like cron (user, groups,
 * variables written ABOVE the job, folder, % in the command). At the end the requests go
 * through the real handlers of /cron and /cron_api, with session and CSRF: the token in the header,
 * every value of the type the page sends, a refusal said in the panel's language, and a line in the
 * audit log for every change done (never one for a change refused or with nothing to change).
 *
 * The test speaks English: the texts of the server are compared in English, read by key from
 * the language files; the page in Italian is checked against it.json, by key.
 *
 * It is run from an empty folder containing "database/" (the SQLite path is relative):
 *   (D=$(mktemp -d) && mkdir $D/database && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.system.CronManagementTest)
 */
public class CronManagementTest {

    static int failed = 0;
    static final PrintStream OUT = System.out;

    static void check(String what, boolean ok) {
        OUT.println((ok ? "  OK   " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static final class FakeSystem implements CronManagement.OsAccess {
        final Map<String, String> crontab = new TreeMap<>();
        final List<String> installLog = new ArrayList<>();
        String log = "";
        boolean refuse;
        /** When set, reading a crontab, the list of them and cron's log fail with these words (a path among them). */
        String broken;
        /** When set, starting a job fails with these words. */
        String brokenStart;
        /** When set, reading the users fails with these words. */
        String brokenUsers;
        Process next;
        List<String> lastArgv;
        Map<String, String> lastEnvironment;
        Path lastFolder;
        final List<CronManagement.User> users = List.of(
                new CronManagement.User("root", 0, 0, "/root"),
                new CronManagement.User("toor", 0, 0, "/root"),
                new CronManagement.User("daemoxcp_web", 1010, 1010, "/nonexistent"),
                new CronManagement.User("daemon", 1, 1, "/root"),
                new CronManagement.User("www", 80, 80, "/nonexistent"),
                new CronManagement.User("pietro", 1001, 1001, "/home/pietro"));

        @Override public synchronized String read(String u) throws IOException {
            if (broken != null) throw new IOException(broken);
            return crontab.get(u);
        }
        @Override public synchronized void install(String u, String t) throws IOException {
            installLog.add("install:" + u);
            if (refuse) throw new IOException("-:3: bad command\nerrors in crontab file, can't install.");
            crontab.put(u, t);
        }
        @Override public synchronized void remove(String u) { installLog.add("remove:" + u); crontab.remove(u); }
        @Override public synchronized List<String> usersWithCrontab() throws IOException {
            if (broken != null) throw new IOException(broken);
            return new ArrayList<>(crontab.keySet());
        }
        @Override public List<CronManagement.User> users() throws IOException {
            if (brokenUsers != null) throw new IOException(brokenUsers);
            return users;
        }
        @Override public List<String> groups(String u) { return "pietro".equals(u) ? List.of("1001", "20", "x") : List.of("0"); }
        @Override public String log() throws IOException {
            if (broken != null) throw new IOException(broken);
            return log;
        }
        @Override public Map<String, String> isSystem() { return Map.of("/etc/crontab", "SHELL=/bin/sh\n0 * * * * root newsyslog\n"); }
        @Override public Process start(List<String> argv, Map<String, String> env, Path folder) throws IOException {
            if (brokenStart != null) throw new IOException(brokenStart);
            lastArgv = argv;
            lastEnvironment = env;
            lastFolder = folder;
            // What comes after chroot's "/" runs for real (env -i -C <folder> NAME=VALUE... <shell> -c <command>), with the
            // environment chroot would get: the same as the system's, without the change of user.
            int slash = argv.indexOf("/");
            ProcessBuilder pb = new ProcessBuilder(argv.subList(slash + 1, argv.size())).redirectErrorStream(true)
                    .directory(folder.toFile());
            pb.environment().clear();
            pb.environment().putAll(env);
            return pb.start();
        }
    }

    static final long[] CLOCK = { ZonedDateTime.of(2026, 10, 2, 10, 0, 0, 0, ZoneId.of("Europe/Rome")).toInstant().toEpochMilli() };
    static FakeSystem f;

    static String v(String text) { return CronVersions.version(text); }

    static JSONObject job(String when, String command) {
        return new JSONObject().put("when", when).put("command", command);
    }

    /** The end of a sentence, as Cron.explain() writes it: capital first letter, full stop. */
    static String sentence(String text) { return Character.toUpperCase(text.charAt(0)) + text.substring(1) + "."; }

    /** The error cron gives for a number outside its field, in the current language. */
    static String outOfRange(String field, int value, int low, int high) {
        return I18n.tr("server.cron.err.outOfRangeLimits", Map.of("field", I18n.tr("server.cron.field." + field),
                "value", value, "low", low, "high", high));
    }

    public static void main(String[] a) throws Exception {
        I18n.setProcessLanguage("en");
        Path versions = Files.createTempDirectory("test-cron-versions");
        f = new FakeSystem();
        CronManagement.os = f;
        CronManagement.versionsFolder = versions;
        CronManagement.clock = () -> CLOCK[0];
        CronManagement.zone = () -> ZoneId.of("Europe/Rome");
        CronRuns.executor = Runnable::run;
        try {
            listOf();
            rootReadOnly();
            edits();
            textAndVersions();
            history();
            failures();
            run();
            oneAtATime();
            handlers();
        } finally {
            try (var s = Files.walk(versions)) { s.sorted((x, y) -> y.compareTo(x)).forEach(p -> p.toFile().delete()); }
        }
        OUT.println("\n" + (failed == 0 ? "ALL GREEN" : failed + " CHECKS FAILED"));
        System.exit(failed > 0 ? 1 : 0);
    }

    static void listOf() {
        OUT.println("\n== List ==");
        f.crontab.put("root", "MAILTO=admin@example.com\n#: Backup\n30 3 * * * /usr/local/bin/backup.sh\n");
        f.crontab.put("daemon", "@reboot /usr/bin/true\n");
        // A user that is no longer in /etc/passwd; its name sorts after root, as the checks below expect.
        f.crontab.put("vanished", "0 0 * * * /usr/bin/true\n");
        f.log = "Oct  2 03:30:00 web1 /usr/sbin/cron[100]: (root) CMD (/usr/local/bin/backup.sh)\n";
        JSONObject e = CronManagement.listOf().body();
        List<String> users = new ArrayList<>();
        for (int k = 0; k < e.getJSONArray("users").length(); k++) users.add(e.getJSONArray("users").getJSONObject(k).getString("name"));
        check("users offered: root and toor (uid 0), the web part's, www, the people, and daemon because it has a crontab: " + users,
                users.equals(List.of("root", "toor", "daemoxcp_web", "daemon", "www", "pietro")));
        JSONArray c = e.getJSONArray("crontab");
        check("three crontabs (daemon, root, vanished)", c.length() == 3);
        JSONObject root = c.getJSONObject(1), old = c.getJSONObject(2);
        check("root: version = fingerprint of the text", root.getString("version").equals(v(f.crontab.get("root"))));
        JSONObject backup = root.getJSONArray("lines").getJSONObject(1);
        check("the job with description, sentence and last run from the log", backup.getString("description").equals("Backup")
                && backup.getString("explanation").equals(sentence(I18n.tr("server.cron.everyDay") + " " + I18n.tr("server.cron.at", Map.of("list", "03:30"))))
                && backup.getString("last").startsWith("2026-10-02T03:30"));
        check("\"vanished\" is not in /etc/passwd: orphan, and it says so", old.optBoolean("orphan")
                && old.getString("warning").contains(I18n.tr("server.cronJobs.orphan", Map.of("user", "vanished"))));
        check("emptyVersion = fingerprint of the empty text", e.getString("emptyVersion").equals(v("")));
        check("/etc/crontab with the user of the job", e.getJSONArray("system").getJSONObject(0).getJSONArray("lines").getJSONObject(1).getString("user").equals("root"));
        f.crontab.remove("vanished");
        f.crontab.remove("daemon");
    }

    /**
     * The user whose crontab the change tests use: a system user that is not root, whose crontab stays editable (www's
     * is emptied by another check). Not root: root's crontab is read-only in the panel (decision 3a of
     * PRIVILEGE-SEPARATION.md, stage 4), checked in rootReadOnly().
     */
    static final String EDITABLE = "daemon";

    /** Root's crontab: shown, never changed nor run from the panel; a site's job can still be moved out of it. */
    static void rootReadOnly() {
        OUT.println("\n== Root's crontab: read-only in the panel ==");
        String text = "MAILTO=admin@example.com\n#: Backup\n30 3 * * * /usr/local/bin/backup.sh\n";
        f.crontab.put("root", text);
        String ver = v(text);
        int installs = f.installLog.size();
        check("adding a job, changing one: 403", CronEdits.save("admin", "root", ver, -1, job("* * * * *", "/usr/bin/true")).status() == 403
                && CronEdits.save("admin", "root", ver, 2, job("0 4 * * *", "/tmp/x.sh")).status() == 403);
        check("turning a job off or on, deleting it: 403", CronEdits.toggle("admin", "root", ver, 2, true).status() == 403
                && CronEdits.toggle("admin", "root", ver, 2, false).status() == 403 && CronEdits.delete("admin", "root", ver, 2).status() == 403);
        check("its variables (SHELL, PATH), its whole text, an old version: 403",
                CronEdits.variables("admin", "root", ver, new JSONArray().put(new JSONObject().put("name", "SHELL").put("value", "/tmp/sh"))).status() == 403
                && CronEdits.saveText("admin", "root", ver, "* * * * * /tmp/x.sh\n").status() == 403
                && CronVersions.restore("admin", "root", ver, "20261002T000000000Z.txt").status() == 403);
        check("run now: 403", CronRuns.run("s", "admin", "root", ver, 2).status() == 403);
        f.crontab.put("toor", text);
        check("toor, uid 0 under another name: every change and run now 403", CronEdits.save("admin", "toor", ver, -1, job("* * * * *", "/usr/bin/true")).status() == 403
                && CronEdits.saveText("admin", "toor", ver, "* * * * * /tmp/x.sh\n").status() == 403
                && CronEdits.variables("admin", "toor", ver, new JSONArray()).status() == 403
                && CronRuns.run("s", "admin", "toor", ver, 2).status() == 403);
        check("the web part's own user: a new job 403 (it holds the sign-in's database)",
                CronEdits.save("admin", "daemoxcp_web", null, -1, job("* * * * *", "/usr/bin/true")).status() == 403);
        check("  nothing installed nor run: the crontab as it was", f.installLog.size() == installs && f.crontab.get("root").equals(text));
        check("  the refusal says why", CronEdits.save("admin", "root", ver, -1, job("* * * * *", "/usr/bin/true")).body().optString("error")
                .equals(I18n.tr("server.cronJobs.readOnly", Map.of("user", "root"))));
        check("reading it, its versions and its history: as before", CronManagement.text("root").status() == 200
                && CronVersions.versions("root").status() == 200 && CronHistory.history("root").status() == 200);
        JSONObject list = CronManagement.listOf().body();
        boolean rootMarked = false, toorMarked = false, webMarked = false, wwwMarked = false;
        for (int i = 0; i < list.getJSONArray("users").length(); i++) {
            JSONObject u = list.getJSONArray("users").getJSONObject(i);
            if (u.getString("name").equals("root")) rootMarked = u.optBoolean("readOnly");
            if (u.getString("name").equals("toor")) toorMarked = u.optBoolean("readOnly");
            if (u.getString("name").equals("daemoxcp_web")) webMarked = u.optBoolean("readOnly");
            if (u.getString("name").equals("www")) wwwMarked = u.optBoolean("readOnly");
        }
        boolean crontabMarked = false, toorCrontabMarked = false;
        for (int i = 0; i < list.getJSONArray("crontab").length(); i++) {
            JSONObject c = list.getJSONArray("crontab").getJSONObject(i);
            if (c.getString("user").equals("root")) crontabMarked = c.optBoolean("readOnly");
            if (c.getString("user").equals("toor")) toorCrontabMarked = c.optBoolean("readOnly");
        }
        check("the list marks root, toor and the web part's user read-only for the page, and only them",
                rootMarked && crontabMarked && toorMarked && toorCrontabMarked && webMarked && !wwwMarked);
        Map<String, String> kinds = new java.util.TreeMap<>();
        for (int i = 0; i < list.getJSONArray("users").length(); i++) {
            JSONObject u = list.getJSONArray("users").getJSONObject(i);
            if (u.has("readOnlyKind")) kinds.put(u.getString("name"), u.getString("readOnlyKind"));
        }
        check("  each with its reason for the page: root for uid 0, panel for the web part's user (" + kinds + ")",
                kinds.equals(Map.of("root", "root", "toor", "root", "daemoxcp_web", "panel")));
        f.crontab.remove("toor");
        String w = f.crontab.getOrDefault(EDITABLE, "");
        check("another user's crontab (" + EDITABLE + "): changed as before (the check's other side)",
                CronEdits.save("admin", EDITABLE, v(w.isEmpty() ? null : w), -1, job("15 4 * * *", "/usr/bin/true")).status() == 200);
        f.crontab.remove(EDITABLE);
    }

    /**
     * Every operation on the crontabs holds CronManagement's monitor, wherever it lives since CLASS-SPLIT.md stage 4f:
     * while another thread holds it, one operation of each class of the split waits for it (with a version that does
     * not match, so that none changes anything once it gets in).
     */
    static void oneAtATime() throws Exception {
        OUT.println("\n== One at a time, across the classes of the split ==");
        String stale = "0".repeat(64);
        Map<String, Runnable> ops = new java.util.LinkedHashMap<>();
        ops.put("CronManagement.text", () -> CronManagement.text(EDITABLE));
        ops.put("CronEdits.saveText", () -> CronEdits.saveText("admin", EDITABLE, stale, "0 0 * * * /usr/bin/true\n"));
        ops.put("CronMoves.move", () -> CronMoves.move("admin", EDITABLE, stale, 0));
        ops.put("CronVersions.versions", () -> CronVersions.versions(EDITABLE));
        ops.put("CronHistory.history", () -> CronHistory.history(EDITABLE));
        ops.put("CronRuns.run", () -> CronRuns.run("session", "admin", EDITABLE, stale, 0));
        String before = f.crontab.get(EDITABLE);
        for (Map.Entry<String, Runnable> op : ops.entrySet()) {
            java.util.concurrent.CountDownLatch held = new java.util.concurrent.CountDownLatch(1);
            Thread holder = new Thread(() -> {
                synchronized (CronManagement.class) {
                    held.countDown();
                    try { Thread.sleep(600); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                }
            });
            holder.start();
            held.await();
            long start = System.nanoTime();
            op.getValue().run();
            long waited = (System.nanoTime() - start) / 1_000_000;
            holder.join();
            check(op.getKey() + " waits while another holds CronManagement's monitor (" + waited + " ms)", waited >= 400);
        }
        check("  and none of them changed the crontab", java.util.Objects.equals(before, f.crontab.get(EDITABLE)));
    }

    static void edits() {
        OUT.println("\n== User names ==");
        for (String u : new String[] { "../etc", "nosuchuser", "", "root;rm", "a/b" }) {
            check("user \"" + u + "\": 404 or 400, nothing installed",
                    CronEdits.save("admin", u, v(""), -1, job("* * * * *", "/usr/bin/true")).status() == 404
                    && CronManagement.text(u).status() == 404);
        }

        OUT.println("\n== A new job, for a user without a crontab ==");
        CronManagement.Reply r = CronEdits.save("admin", "pietro", v(""), -1,
                job("0 4 * * *", "/home/pietro/bin/cleanup.sh").put("description", "Cleanup").put("errorsOnly", true));
        check("200, and the text is the one cron wants: " + f.crontab.get("pietro").replace("\n", "|"), r.status() == 200
                && f.crontab.get("pietro").equals("#: Cleanup\n0 4 * * * -n /home/pietro/bin/cleanup.sh\n"));
        check("the new version is the one of the installed text", r.body().getString("version").equals(v(f.crontab.get("pietro"))));
        int installs = f.installLog.size();
        r = CronEdits.save("admin", "pietro", v(""), -1, job("* * * * *", "/usr/bin/true"));
        check("with the old version: 409, and nothing is installed", r.status() == 409 && f.installLog.size() == installs);

        OUT.println("\n== What does not get through ==");
        String ver = v(f.crontab.get("pietro"));
        String minutes = I18n.tr("server.cron.field.minutes");
        Object[][] cases = {
                { job("", "/usr/bin/true"), I18n.tr("server.cronJobs.noSchedule") },
                { job("* * * * * *", "/usr/bin/true"), I18n.tr("server.cron.err.onlyFields") },
                { job("@reboot @daily", "/usr/bin/true"), I18n.tr("server.cron.err.onlyFields") },
                { job("5-1 * * * *", "/usr/bin/true"), I18n.tr("server.cron.warn.backwards", Map.of("field", minutes, "range", "5-1")) },
                { job("61 * * * *", "/usr/bin/true"), outOfRange("minutes", 61, 0, 59) },
                { job("* * * * *", ""), I18n.tr("server.cronJobs.noCommand") },
                { job("* * * * *", "echo naïve"), I18n.tr("server.cronJobs.commandChars") },
                { job("* * * * *", "echo a\nb"), I18n.tr("server.cronJobs.commandChars") },
                { job("* * * * *", "-n /usr/bin/true"), I18n.tr("server.cronJobs.commandDash") },
                { job("* * * * *", "x".repeat(901)), I18n.tr("server.cronJobs.commandTooLong", Map.of("n", 900)) },
                { job("* * * * *", "/usr/bin/true").put("description", "naïve"), I18n.tr("server.cronJobs.descriptionChars") },
                { job("* * * * *", "/usr/bin/true").put("description", "d".repeat(201)), I18n.tr("server.cronJobs.descriptionTooLong", Map.of("n", 200)) },
                { job("ü * * * *", "/usr/bin/true"), I18n.tr("server.cronJobs.badSchedule") },
                // As the page sends them (r4): a space at a text's start or end refused, never trimmed.
                { job("   ", "/usr/bin/true"), I18n.tr("server.cronJobs.noSchedule") },
                { job(" * * * * *", "/usr/bin/true"), I18n.tr("server.cronJobs.scheduleEdges") },
                { job("* * * * * ", "/usr/bin/true"), I18n.tr("server.cronJobs.scheduleEdges") },
                { job("* * * * *", "  "), I18n.tr("server.cronJobs.noCommand") },
                { job("* * * * *", " /usr/bin/true"), I18n.tr("server.cronJobs.commandEdges") },
                { job("* * * * *", "/usr/bin/true "), I18n.tr("server.cronJobs.commandEdges") },
                { job("* * * * *", "/usr/bin/true").put("description", " Backup"), I18n.tr("server.cronJobs.descriptionEdges") },
                { job("* * * * *", "/usr/bin/true").put("description", "Backup "), I18n.tr("server.cronJobs.descriptionEdges") },
                // And of the type the page sends: never turned into a string or a boolean.
                { new JSONObject().put("when", 5).put("command", "/usr/bin/true"), field("when") },
                { new JSONObject().put("when", "* * * * *").put("command", true), field("command") },
                { job("* * * * *", "/usr/bin/true").put("description", JSONObject.NULL), field("description") },
                { job("* * * * *", "/usr/bin/true").put("errorsOnly", "true"), field("errorsOnly") },
                { job("* * * * *", "/usr/bin/true").put("noLog", 1), field("noLog") },
                { job("* * * * *", "/usr/bin/true").put("off", "false"), field("off") } };
        for (Object[] c : cases) {
            r = CronEdits.save("admin", "pietro", ver, -1, (JSONObject) c[0]);
            check("\"" + ((JSONObject) c[0]).opt("when") + "\" / \"" + abbreviate(String.valueOf(((JSONObject) c[0]).opt("command")))
                    + "\" " + ((JSONObject) c[0]).keySet().stream().filter(k -> !k.equals("when") && !k.equals("command")).sorted()
                            .map(k -> k + "=" + ((JSONObject) c[0]).get(k)).toList() + ": 400 \""
                    + abbreviate(r.body().optString("error")) + "\"", r.status() == 400 && r.body().optString("error").contains((String) c[1]));
        }
        check("and the crontab is still the one from before", v(f.crontab.get("pietro")).equals(ver));

        OUT.println("\n== The untouched lines stay identical, byte for byte ==");
        String text = "# root's jobs\n# comment with an odd byte: ü\nMAILTO=admin@example.com\n\n"
                + "#: Backup\n30 3 * * * /usr/local/bin/backup.sh\n"
                + "  */5 * * * *\t/usr/local/bin/check.sh  \n"
                + "PATH=/usr/local/bin:/usr/bin:/bin\n"
                + "@reboot /usr/local/bin/startup.sh\n";
        f.crontab.put(EDITABLE, text);
        // Lines: 0-1 comments, 2 MAILTO, 3 empty, 4 Backup (with its description), 5 `check`, 6 PATH, 7 @reboot.
        r = CronEdits.save("admin", EDITABLE, v(text), 4, job("0 2 * * *", "/usr/local/bin/backup.sh --all").put("description", "Backup"));
        String expected = text.replace("30 3 * * * /usr/local/bin/backup.sh\n", "0 2 * * * /usr/local/bin/backup.sh --all\n");
        check("only that job changed", r.status() == 200 && f.crontab.get(EDITABLE).equals(expected));
        r = CronEdits.toggle("admin", EDITABLE, v(expected), 5, true);
        // "#[off] " is the panel's mark of a disabled job (Cron.OFF_MARK).
        String off = expected.replace("  */5 * * * *\t/usr/local/bin/check.sh  \n", "#[off]   */5 * * * *\t/usr/local/bin/check.sh  \n");
        check("disabled: \"" + Cron.OFF_MARK + "\" in front, the rest identical", r.status() == 200 && f.crontab.get(EDITABLE).equals(off));
        r = CronEdits.toggle("admin", EDITABLE, v(off), 5, false);
        check("enabled again: the line comes back identical, spaces and tab included", r.status() == 200 && f.crontab.get(EDITABLE).equals(expected));
        // A job disabled with the mark used until 25/11/2026 (Cron.LEGACY_OFF_MARK) is switched on all the same.
        String legacyOff = expected.replace("  */5 * * * *\t/usr/local/bin/check.sh  \n", Cron.LEGACY_OFF_MARK + "  */5 * * * *\t/usr/local/bin/check.sh  \n");
        f.crontab.put(EDITABLE, legacyOff);
        r = CronEdits.toggle("admin", EDITABLE, v(legacyOff), 5, false);
        check("enabled from the old mark: the line comes back identical", r.status() == 200 && f.crontab.get(EDITABLE).equals(expected));
        // At every start the old mark of the disabled jobs moves to the current one, in every crontab (RootPartStart.bootRepairs).
        f.crontab.put(EDITABLE, legacyOff);
        int moved = CronMoves.moveOldOffMarks();
        check("at start the old mark becomes the current one, and nothing else moves", moved == 1 && f.crontab.get(EDITABLE).equals(off));
        check("a second start finds nothing to move", CronMoves.moveOldOffMarks() == 0 && f.crontab.get(EDITABLE).equals(off));
        check("onlyMarksChanged refuses a change that is not the mark",
                !CronMoves.onlyMarksChanged(legacyOff, off.replace("check.sh", "other.sh")));
        f.crontab.put(EDITABLE, expected);
        check("a line that is not a job (a comment): 400", CronEdits.toggle("admin", EDITABLE, v(expected), 0, true).status() == 400);
        check("an index outside the file: 400", CronEdits.delete("admin", EDITABLE, v(expected), 99).status() == 400);
        r = CronEdits.save("admin", EDITABLE, v(expected), 1, job("* * * * *", "/usr/bin/true"));
        check("\"editing\" a comment as if it were a job: 400", r.status() == 400);

        f.crontab.put("www", "61 * * * * broken\n0 * * * * /usr/bin/true\n");
        r = CronEdits.toggle("admin", "www", v(f.crontab.get("www")), 0, true);
        check("disabling a job with errors: 400", r.status() == 400);
        r = CronEdits.toggle("admin", "www", v(f.crontab.get("www")), 1, true);
        check("and as long as there is a line with errors, no change gets through: " + abbreviate(r.body().optString("error")),
                r.status() == 400 && r.body().getString("error").contains(
                        I18n.tr("server.cronm.lineErrors", Map.of("n", "1", "err", outOfRange("minutes", 61, 0, 59)))));
        r = CronEdits.delete("admin", "www", v(f.crontab.get("www")), 0);
        check("but it can be deleted", r.status() == 200 && f.crontab.get("www").equals("0 * * * * /usr/bin/true\n"));
        r = CronEdits.delete("admin", "www", v(f.crontab.get("www")), 0);
        check("last job deleted: the crontab goes away (crontab -r)", r.status() == 200 && !f.crontab.containsKey("www")
                && f.installLog.get(f.installLog.size() - 1).equals("remove:www"));

        OUT.println("\n== Variables ==");
        String previous = f.crontab.get(EDITABLE);
        r = CronEdits.variables("admin", EDITABLE, v(previous), new JSONArray()
                .put(new JSONObject().put("name", "MAILTO").put("value", ""))
                .put(new JSONObject().put("name", "SHELL").put("value", "/bin/sh")));
        String after = f.crontab.get(EDITABLE);
        check("the variables at the top replaced, empty MAILTO between double quotes", r.status() == 200
                && after.contains("\nMAILTO=\"\"\nSHELL=/bin/sh\n\n#: Backup") && !after.contains("admin@example.com"));
        check("the one after a job (PATH) stays where it was", after.contains("check.sh  \nPATH=/usr/local/bin:/usr/bin:/bin\n@reboot"));
        check("the comments at the top stay", after.startsWith("# root's jobs\n# comment with an odd byte: ü\n"));
        Object[][] bad = {
                { new JSONObject().put("name", "1A").put("value", "x"), I18n.tr("server.cronJobs.badVariableName") },
                { new JSONObject().put("name", "A B").put("value", "x"), I18n.tr("server.cronJobs.badVariableName") },
                { new JSONObject().put("name", " A").put("value", "x"), I18n.tr("server.cronJobs.badVariableName") },
                { new JSONObject().put("name", "A ").put("value", "x"), I18n.tr("server.cronJobs.badVariableName") },
                { new JSONObject().put("name", 5).put("value", "x"), I18n.tr("server.cronJobs.badVariable") },
                { new JSONObject().put("name", "A"), I18n.tr("server.cronJobs.badVariable") },
                { new JSONObject().put("name", "A").put("value", 1), I18n.tr("server.cronJobs.badVariable") },
                { new JSONObject().put("name", "A").put("value", JSONObject.NULL), I18n.tr("server.cronJobs.badVariable") },
                { new JSONObject().put("name", "A").put("value", " \"x'"), I18n.tr("server.cron.err.bothQuotes", Map.of("name", "A")) },
                { new JSONObject().put("name", "A").put("value", "naïve"), I18n.tr("server.cronJobs.badValue", Map.of("name", "A")) } };
        for (Object[] m : bad) {
            r = CronEdits.variables("admin", EDITABLE, v(after), new JSONArray().put(m[0]));
            check(m[0] + ": 400", r.status() == 400 && r.body().getString("error").contains((String) m[1]));
        }
        r = CronEdits.variables("admin", EDITABLE, v(after), new JSONArray()
                .put(new JSONObject().put("name", "A").put("value", "1")).put(new JSONObject().put("name", "A").put("value", "2")));
        check("a repeated variable: 400", r.status() == 400);
        r = CronEdits.variables("admin", EDITABLE, v(after), new JSONArray().put(new JSONObject().put("name", "GREETING").put("value", " hello ")));
        check("a value keeps its spaces, between quotes as cron reads them", r.status() == 200
                && f.crontab.get(EDITABLE).contains("\nGREETING=\" hello \"\n"));
    }

    static void textAndVersions() throws Exception {
        OUT.println("\n== The text written by hand ==");
        String current = f.crontab.get(EDITABLE);
        CronManagement.Reply r = CronEdits.saveText("admin", EDITABLE, v(current), "MAILTO=\"\"\r\n0 1 * * * /usr/bin/true");
        check("Windows newlines removed, newline at the end added", r.status() == 200 && f.crontab.get(EDITABLE).equals("MAILTO=\"\"\n0 1 * * * /usr/bin/true\n"));
        current = f.crontab.get(EDITABLE);
        check("an accented letter: 400", CronEdits.saveText("admin", EDITABLE, v(current), "# naïve\n").status() == 400);
        check("a line of 1000 characters: 400", CronEdits.saveText("admin", EDITABLE, v(current), "# " + "x".repeat(998) + "\n").status() == 400);
        r = CronEdits.saveText("admin", EDITABLE, v(current), "0 1 * * * /usr/bin/true\n# ok\n0 25 * * * /usr/bin/false\n");
        check("a wrong line: 400 with its number: " + r.body().optString("error"), r.status() == 400
                && r.body().getString("error").contains(I18n.tr("server.cronm.lineErrors", Map.of("n", "3", "err", outOfRange("hours", 25, 0, 23)))));
        int versionsBefore = CronVersions.versions(EDITABLE).body().getJSONArray("versions").length();
        f.refuse = true;
        CronManagement.Reply[] refused = new CronManagement.Reply[1];
        String read = v(current);
        String said = logged(() -> refused[0] = CronEdits.saveText("admin", EDITABLE, read, "0 2 * * * /usr/bin/true\n"));
        f.refuse = false;
        r = refused[0];
        // crontab(1)'s words name a file of its own and may hold a path: the panel's log has them, the page its sentence (r19).
        check("crontab refuses: 400 with the panel's sentence, crontab as it was", r.status() == 400
                && r.body().getString("error").equals(I18n.tr("server.cronJobs.rejected")) && f.crontab.get(EDITABLE).equals(current));
        check("  crontab's words in the panel's log, not in the answer", said.contains("errors in crontab file")
                && !r.body().toString().contains("errors in crontab file"));
        check("and no extra copy among the versions", CronVersions.versions(EDITABLE).body().getJSONArray("versions").length() == versionsBefore);

        OUT.println("\n== Previous versions ==");
        for (int k = 0; k < 25; k++) {
            CLOCK[0] += 1000;
            String t = f.crontab.get(EDITABLE);
            CronEdits.saveText("admin", EDITABLE, v(t), "0 " + (k % 24) + " * * * /usr/bin/true #" + k + "\n");
        }
        JSONArray vs = CronVersions.versions(EDITABLE).body().getJSONArray("versions");
        check("20 are kept, most recent first: " + vs.length(), vs.length() == 20
                && vs.getJSONObject(0).getString("file").compareTo(vs.getJSONObject(1).getString("file")) > 0);
        try (var s = Files.list(CronManagement.versionsFolder.resolve(EDITABLE))) {
            List<Path> all = s.toList();
            boolean ownerOnly = Files.getPosixFilePermissions(CronManagement.versionsFolder.resolve(EDITABLE))
                    .equals(java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
            for (Path x : all)
                ownerOnly &= Files.getPosixFilePermissions(x).equals(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
            check("and on disk they are 20 files, readable only by the owner (folder 700, files 600)", all.size() == 20 && ownerOnly);
        }
        String file = vs.getJSONObject(0).getString("file");
        String content = CronVersions.version(EDITABLE, file).body().getString("text");
        check("the last copy is the text from before the last change", content.equals("0 23 * * * /usr/bin/true #23\n"));
        check("a made-up file name or one with ../: 404", CronVersions.version(EDITABLE, "../../etc/passwd").status() == 404
                && CronVersions.version(EDITABLE, "20261002T000000000Z.txt").status() == 404);
        String now = f.crontab.get(EDITABLE);
        r = CronVersions.restore("admin", EDITABLE, v(now), file);
        check("restored", r.status() == 200 && f.crontab.get(EDITABLE).equals(content));
        check("and the current one ended up among the versions", CronVersions.version(EDITABLE,
                CronVersions.versions(EDITABLE).body().getJSONArray("versions").getJSONObject(0).getString("file")).body().getString("text").equals(now));
        check("restoring with the old version: 409", CronVersions.restore("admin", EDITABLE, v(now), file).status() == 409);
        r = CronEdits.saveText("admin", EDITABLE, v(f.crontab.get(EDITABLE)), "  \n");
        check("empty text: the crontab goes away", r.status() == 200 && !f.crontab.containsKey(EDITABLE));
    }

    static void history() {
        OUT.println("\n== History, from the cron log ==");
        ZonedDateTime newYear = ZonedDateTime.of(2027, 1, 1, 0, 5, 0, 0, ZoneId.of("Europe/Rome"));
        String log = "Dec 31 23:59:00 web1 /usr/sbin/cron[1]: (root) CMD (/usr/bin/old)\n"
                + "Jan  1 00:00:00 web1 /usr/sbin/cron[2]: (www) CMD (/usr/local/bin/php /www/cron.php)\n"
                + "Jan  1 00:01:00 web1 /usr/sbin/cron[3]: (root) RELOAD (tabs/root)\n"
                + "2027-01-01T00:02:00.123456+01:00 web1 /usr/sbin/cron 4 - - (root) CMD (newsyslog)\n"
                + "unrelated line\n";
        List<CronHistory.LogEntry> entries = CronHistory.entries(log, newYear);
        check("three runs (not RELOAD and unrelated lines): " + entries.size(), entries.size() == 3);
        check("31 December, read on the first of January, is from the year before", entries.get(0).when().startsWith("2026-12-31T23:59:00"));
        check("syslogd -O rfc5424 recognized", entries.get(2).command().equals("newsyslog") && entries.get(2).when().startsWith("2027-01-01T00:02:00"));
        f.log = log;
        long backTo = CLOCK[0];
        CLOCK[0] = newYear.toInstant().toEpochMilli();
        JSONArray s = CronHistory.history("root").body().getJSONArray("entries");
        check("root's history, most recent first", s.length() == 2 && s.getJSONObject(0).getString("command").equals("newsyslog"));
        CLOCK[0] = backTo;
        check("user with odd characters: 400", CronHistory.history("../x").status() == 400);
    }

    static void failures() {
        OUT.println("\n== A failure said by its kind, its words only in the panel's log (r19) ==");
        String words = "/var/cron/tabs/" + EDITABLE + ": Permission denied";
        String version = v(f.crontab.get(EDITABLE)), pietro = f.crontab.get("pietro");
        record Case(String what, String key, boolean users, java.util.function.Supplier<CronManagement.Reply> call) {}
        List<Case> cases = List.of(
                new Case("the list", "readAllFailed", false, CronManagement::listOf),
                new Case("a crontab's text", "readFailed", false, () -> CronManagement.text(EDITABLE)),
                new Case("cron's log", "logFailed", false, () -> CronHistory.history("root")),
                new Case("a change", "changeFailed", false, () -> CronEdits.save("admin", EDITABLE, version, -1, job("* * * * *", "/usr/bin/true"))),
                new Case("a run", "runFailed", false, () -> CronRuns.run("session-1", "admin", "pietro", v(pietro), 0)),
                new Case("the versions", "versionsFailed", true, () -> CronVersions.versions(EDITABLE)),
                new Case("a version", "versionFailed", true, () -> CronVersions.version(EDITABLE, "20261002T000000000Z.txt")));
        for (Case c : cases) {
            CronManagement.Reply[] r = new CronManagement.Reply[1];
            if (c.users()) f.brokenUsers = words; else f.broken = words;
            String said;
            try {
                said = logged(() -> r[0] = c.call().get());
            } finally {
                f.broken = null;
                f.brokenUsers = null;
            }
            check(c.what() + ": 500, said by its kind, the words only in the panel's log: \"" + abbreviate(r[0].body().optString("error")) + "\"",
                    r[0].status() == 500 && !r[0].body().getBoolean("success")
                    && r[0].body().getString("error").equals(I18n.tr("server.cronJobs." + c.key(), Map.of("error", "IOException")))
                    && !r[0].body().toString().contains("Permission denied") && said.contains(words));
        }
        check("  and nothing changed", v(f.crontab.get(EDITABLE)).equals(version) && java.util.Objects.equals(f.crontab.get("pietro"), pietro));
    }

    /** The person of the fake /etc/passwd, by name: the list also has root, toor, daemon and www. */
    static CronManagement.User person() {
        return f.users.stream().filter(u -> u.name().equals("pietro")).findFirst().orElseThrow();
    }

    static void run() throws Exception {
        OUT.println("\n== Run now: prepared as cron prepares it ==");
        String t = "MAILTO=admin@example.com\nPATH=/opt/bin:/usr/bin:/bin\nLOGNAME=fake\nHOME=/tmp\n"
                + "#: Greeting\n* * * * * echo \"user=$USER logname=$LOGNAME home=$HOME path=$PATH\"; pwd; cat%line one%line \\% two\n"
                + "AFTER=yes\n0 0 * * * echo $AFTER\n";
        f.crontab.put("pietro", t);
        List<Cron.Line> lines = Cron.read(t, false);
        CronRuns.Prepared p = CronRuns.prepare(person(), List.of("1001", "20"), lines, 4);
        check("argv: chroot -u 1001 -g 1001 -G 1001,20 / env -i -C <HOME>: " + p.argv(),
                p.argv().size() > 15 && p.argv().subList(0, 12).equals(List.of("/usr/sbin/chroot", "-u", "1001", "-g", "1001", "-G", "1001,20", "/",
                        "/usr/bin/env", "-i", "-C", "/tmp")));
        check("then the job's variables, set after the drop to the user",
                p.argv().size() > 15 && p.argv().subList(12, p.argv().size() - 3).equals(List.of("HOME=/tmp", "LOGNAME=pietro",
                        "MAILTO=admin@example.com", "PATH=/opt/bin:/usr/bin:/bin", "SHELL=/bin/sh", "USER=pietro")));
        check("then the shell: /bin/sh -c <command>", p.argv().subList(p.argv().size() - 3, p.argv().size() - 1).equals(List.of("/bin/sh", "-c")));
        check("the command without the part after the %", p.argv().get(p.argv().size() - 1).endsWith("pwd; cat"));
        check("the input: the lines after the %, with \\% staying %", "line one\nline % two\n".equals(p.input()));
        Map<String, String> env = p.environment();
        check("PATH and MAILTO from the crontab", env.get("PATH").equals("/opt/bin:/usr/bin:/bin") && env.get("MAILTO").equals("admin@example.com"));
        check("LOGNAME and USER are the user even if the crontab says otherwise (like cron)", env.get("LOGNAME").equals("pietro") && env.get("USER").equals("pietro"));
        check("HOME from the crontab, and the folder is that one", env.get("HOME").equals("/tmp") && p.folder().equals(Path.of("/tmp")));
        check("SHELL /bin/sh by default", env.get("SHELL").equals("/bin/sh"));
        check("a variable written AFTER the job does not apply to it", !env.containsKey("AFTER"));
        CronRuns.Prepared p2 = CronRuns.prepare(person(), List.of("1001"), lines, 6);
        check("...and it applies to the job below", "yes".equals(p2.environment().get("AFTER")));
        CronRuns.Prepared p3 = CronRuns.prepare(person(), List.of("1001"), Cron.read("0 0 * * * x\n", false), 0);
        check("without PATH in the crontab: the one of the FreeBSD login class, plus ~/bin",
                p3.environment().get("PATH").equals(CronRuns.PATH_CRON + ":/home/pietro/bin") && p3.environment().get("HOME").equals("/home/pietro"));
        check("a HOME that is not there: the job goes to / (env -C /), as before", p3.argv().size() > 12 && p3.argv().subList(8, 12).equals(List.of("/usr/bin/env", "-i", "-C", "/")));

        // The loader's variables in a crontab: until 28/11/2026 they were the environment of chroot, which runs as root
        // until it drops to the user, so LD_PRELOAD ran a site's library as uid 0 (measured on the VM).
        List<Cron.Line> preload = Cron.read("LD_PRELOAD=/home/pietro/evil.so\nLD_LIBRARY_PATH=/home/pietro\n0 0 * * * true\n", false);
        CronRuns.Prepared pp = CronRuns.prepare(person(), List.of("1001"), preload, 2);
        int envAt = pp.argv().indexOf("/usr/bin/env");
        check("LD_PRELOAD and LD_LIBRARY_PATH of the crontab: only after env -i, never before the drop",
                envAt == 8 && pp.argv().indexOf("LD_PRELOAD=/home/pietro/evil.so") > envAt
                        && pp.argv().indexOf("LD_LIBRARY_PATH=/home/pietro") > envAt
                        && pp.argv().subList(0, envAt).stream().noneMatch(a -> a.contains("LD_")));
        f.crontab.put("pietro", "SHELL=A=b\n0 0 * * * true\n");
        f.lastArgv = null;
        CronManagement.Reply badShell = CronRuns.run("session-1", "admin", "pietro", v(f.crontab.get("pietro")), 1);
        check("a SHELL that env(1) would read as a variable: 400 with its reason, nothing run", badShell.status() == 400
                && badShell.body().optString("error").equals(I18n.tr("server.cronJobs.badShell")) && f.lastArgv == null);
        f.crontab.put("pietro", t);

        OUT.println("\n== Run now: for real (without chroot) ==");
        CronManagement.Reply r = CronRuns.run("session-1", "admin", "pietro", v(t), 4);
        JSONObject e = r.body();
        check("202, finished, code 0", r.status() == 202 && e.getBoolean("finished") && e.getInt("exitCode") == 0);
        check("the groups that are not numbers do not go to chroot -G", f.lastArgv.get(6).equals("1001,20"));
        check("chroot's own environment: the panel's fixed one, no variable of the crontab", f.lastEnvironment.equals(RunAs.environment())
                && f.lastFolder.equals(Path.of("/")));
        check("the output: variables, folder and input: " + e.getString("output").replace("\n", "|"),
                e.getString("output").equals("user=pietro logname=pietro home=/tmp path=/opt/bin:/usr/bin:/bin\n/tmp\nline one\nline % two\n"));
        String id = e.getString("id");
        check("the session that started it sees the status, another one does not",
                CronRuns.runStatus("session-1", id).status() == 200 && CronRuns.runStatus("session-2", id).status() == 404);
        check("with the old version: 409", CronRuns.run("session-1", "admin", "pietro", v(""), 4).status() == 409);
        check("a line that is not a job: 400", CronRuns.run("session-1", "admin", "pietro", v(t), 0).status() == 400);
        f.crontab.put("www", "61 * * * * broken\n");
        check("a job with errors: 400", CronRuns.run("session-1", "admin", "www", v(f.crontab.get("www")), 0).status() == 400);
        f.crontab.remove("www");

        String big = "* * * * * head -c 300000 /dev/zero | tr '\\\\0' x; exit 3\n";
        f.crontab.put("pietro", big);
        e = CronRuns.run("session-1", "admin", "pietro", v(big), 0).body();
        check("output over 256 KB: cut, and the exit code is there (3)", e.getBoolean("truncated")
                && e.getString("output").length() == CronManagement.MAX_OUTPUT && e.getInt("exitCode") == 3);

        OUT.println("\n== Stopping, and no more than three at once ==");
        CronRuns.executor = job -> { Thread th = new Thread(job); th.setDaemon(true); th.start(); };
        String slow = "* * * * * sleep 30\n";
        f.crontab.put("pietro", slow);
        List<String> ids = new ArrayList<>();
        for (int k = 0; k < 3; k++) ids.add(CronRuns.run("s", "admin", "pietro", v(slow), 0).body().getString("id"));
        r = CronRuns.run("s", "admin", "pietro", v(slow), 0);
        check("the fourth at once: 429", r.status() == 429);
        long start = System.currentTimeMillis();
        for (String x : ids) CronRuns.stop("s", x);
        boolean all = false;
        while (!all && System.currentTimeMillis() - start < 15000) {
            Thread.sleep(100);
            all = ids.stream().allMatch(x -> CronRuns.runStatus("s", x).body().getBoolean("finished"));
        }
        JSONObject s0 = CronRuns.runStatus("s", ids.get(0)).body();
        check("stopped quickly (" + (System.currentTimeMillis() - start) + " ms), marked as stopped", all && s0.getBoolean("stopped"));
        check("stopping the run of another session: 404", CronRuns.stop("other", ids.get(0)).status() == 404);
        CronRuns.executor = Runnable::run;
    }

    static void handlers() throws Exception {
        OUT.println("\n== The real handlers of /cron and /cron_api ==");
        PrintStream realOut = System.out;
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        Main.dbManager = new DatabaseManager();
        if (Main.dbManager.check_tables() < 2) { Main.dbManager.create_tables(); Main.dbManager.insert_data_default(); }
        // A session is valid only for an administrator who exists (SessionView, stage 6): the sign-in's database ready,
        // and the administrator in it.
        Main.dbManager.ensureAuthTablesExist();
        org.daemoxcp.web.security.AuthStore.migrate();
        org.daemoxcp.web.security.AuthStore.createAdmin("admin");
        Main.sessionsManager = new WebSessions();
        String sid = (String) Main.sessionsManager.Add_Session(FakeExchange.UA, FakeExchange.IP)[1];
        Main.sessionsManager.setUsername(sid, "admin");
        String prefix;
        try (var rs = Main.dbManager.get_data_config()) { rs.next(); prefix = rs.getString("panel_sessions_prefix"); }
        System.setOut(realOut);
        FakeExchange.cookie = prefix + "=" + sid;
        String csrf = Main.sessionsManager.getCsrfToken(sid);
        CronApi api = new CronApi();
        SimplePage page = new SimplePage(org.daemoxcp.web.content.PanelContent::getCronHtml);
        f.crontab.clear();
        f.crontab.put("pietro", "0 4 * * * /usr/bin/true\n");

        FakeExchange s = FakeExchange.run(page, new FakeExchange("GET", "/cron", null));
        check("/cron without a session: 302 to the login", s.status == 302 && "/index".equals(s.responseHeaders.getFirst("Location")));
        // The page follows the browser's language: in Italian it is checked against it.json, by key.
        String newJobIt = I18n.t("it", "cronPage.newJob"), newJobEn = I18n.t("en", "cronPage.newJob");
        FakeExchange italian = new FakeExchange("GET", "/cron", null).withCookie();
        italian.requestHeaders.add("Accept-Language", "it-IT,it;q=0.9");
        s = FakeExchange.run(page, italian);
        check("/cron with the session: the page with the CSRF token", s.status == 200 && s.text().contains(newJobIt)
                && s.text().contains("value=\"" + csrf + "\""));
        s = FakeExchange.run(page, new FakeExchange("GET", "/cron", null).withCookie());
        check("/cron without a language asked for: in English", s.status == 200 && s.text().contains(newJobEn)
                && !s.text().contains(newJobIt));
        s = FakeExchange.run(api, new FakeExchange("GET", "/cron_api?action=list", null));
        check("/cron_api without a session: 401", s.status == 401);
        s = FakeExchange.run(api, new FakeExchange("GET", "/cron_api?action=list", null).withCookie());
        check("list: 200, no-store", s.status == 200 && s.json().getBoolean("success") && "no-store".equals(s.responseHeaders.getFirst("Cache-Control")));
        s = FakeExchange.run(api, new FakeExchange("GET", "/cron_api?action=explain&when=" + java.net.URLEncoder.encode("*/15 9-17 * * 1-5", StandardCharsets.UTF_8), null).withCookie());
        // The handler is called here without the language of a request: it answers in the process language.
        String explained = sentence(I18n.tr("server.cron.everyNMinutes", Map.of("n", 15)) + ", "
                + I18n.tr("server.cron.betweenHours", Map.of("from", "09", "to", "17")) + ", " + I18n.tr("server.cron.weekdays"));
        check("explain: " + s.json().optString("explanation"), s.status == 200 && s.json().getString("explanation").equals(explained));
        s = FakeExchange.run(api, new FakeExchange("GET", "/cron_api?action=unknown", null).withCookie());
        check("unknown action: 400", s.status == 400);
        s = FakeExchange.run(api, new FakeExchange("GET", "/cron_api?action=explain&when=" + java.net.URLEncoder.encode(" * * * * *", StandardCharsets.UTF_8), null).withCookie());
        check("explain a schedule with a space at its start: 400, said while it is written", s.status == 400
                && s.json().getString("error").equals(I18n.tr("server.cronJobs.scheduleEdges")));
        s = FakeExchange.run(api, new FakeExchange("GET", "/cron_api?action=unknown", null).withCookie());
        check("unknown action: 400, said", s.status == 400 && !s.json().getBoolean("success")
                && s.json().getString("error").equals(I18n.tr("server.common.unknownRequest")));

        OUT.println("\n== Changes: the token in the header, the values of their type, a line for each ==");
        String vp = v(f.crontab.get("pietro"));
        JSONObject delete = new JSONObject().put("action", "delete").put("user", "pietro").put("version", vp).put("index", 0);
        s = FakeExchange.run(api, new FakeExchange("POST", "/cron_api", delete.toString()).withCookie());
        check("POST without the CSRF token: 403, nothing deleted", s.status == 403 && f.crontab.containsKey("pietro"));
        s = FakeExchange.run(api, new FakeExchange("POST", "/cron_api", delete.toString()).withCookie().withToken("wrong"));
        check("POST with the wrong CSRF token: 403, nothing deleted", s.status == 403 && f.crontab.containsKey("pietro"));
        s = FakeExchange.run(api, new FakeExchange("POST", "/cron_api", new JSONObject(delete.toString()).put("csrf_token", csrf).toString()).withCookie());
        check("the token in the body, as until 06/12/2026: 403, nothing deleted", s.status == 403 && f.crontab.containsKey("pietro"));
        s = FakeExchange.run(api, new FakeExchange("POST", "/cron_api", "x".repeat(200_001)).withCookie().withToken(csrf));
        check("body over 200 KB: 413", s.status == 413);
        s = FakeExchange.run(api, new FakeExchange("POST", "/cron_api", "x".repeat(200_001)).withCookie());
        check("  the same body without the token: 403, the token looked at before the body", s.status == 403);
        s = FakeExchange.run(api, new FakeExchange("PUT", "/cron_api", "{}").withCookie().withToken(csrf));
        check("PUT: 405 with Allow", s.status == 405 && "GET, POST".equals(s.responseHeaders.getFirst("Allow")));
        Object[][] wrong = {
                { new JSONObject().put("action", 5), I18n.tr("server.common.unknownRequest"), "an action that is a number" },
                { new JSONObject().put("action", "format"), I18n.tr("server.common.unknownRequest"), "an action of no one's" },
                { new JSONObject(delete.toString()).put("user", 7), field("user"), "a user that is a number" },
                { new JSONObject(delete.toString()).put("user", JSONObject.NULL), field("user"), "a user null" },
                { new JSONObject().put("action", "delete").put("version", vp).put("index", 0), field("user"), "a delete without its user" },
                { new JSONObject(delete.toString()).put("version", 1), field("version"), "a version that is a number" },
                { new JSONObject(delete.toString()).put("index", "0"), field("index"), "an index that is a string" },
                { new JSONObject(delete.toString()).put("index", 0.5), field("index"), "an index with a fraction" },
                { new JSONObject().put("action", "save").put("user", "pietro").put("version", vp).put("index", -1).put("job", job("* * * * *", "/usr/bin/true")),
                        field("index"), "a save at a negative index" },
                { new JSONObject().put("action", "save").put("user", "pietro").put("version", vp).put("job", "x"), field("job"), "a job that is a string" },
                { new JSONObject().put("action", "toggle").put("user", "pietro").put("version", vp).put("index", 0).put("off", "true"), field("off"), "an off that is a string" },
                { new JSONObject().put("action", "toggle").put("user", "pietro").put("version", vp).put("index", 0), field("off"), "a switch without off" },
                { new JSONObject().put("action", "variables").put("user", "pietro").put("version", vp).put("variables", "A=1"), field("variables"), "variables that are a string" },
                { new JSONObject().put("action", "text").put("user", "pietro").put("version", vp).put("text", new JSONArray()), field("text"), "a text that is a list" },
                { new JSONObject().put("action", "restore").put("user", "pietro").put("version", vp).put("file", 3), field("file"), "a file that is a number" },
                { new JSONObject().put("action", "stop").put("id", 9), field("id"), "a run that is a number" } };
        for (Object[] w : wrong) {
            s = FakeExchange.run(api, new FakeExchange("POST", "/cron_api", w[0].toString()).withCookie().withToken(csrf));
            check(w[2] + ": 400, \"" + abbreviate(s.json().optString("error")) + "\"", s.status == 400 && !s.json().getBoolean("success")
                    && s.json().getString("error").equals(w[1]));
        }
        check("  and nothing changed, nothing written in the audit log", f.crontab.get("pietro").equals("0 4 * * * /usr/bin/true\n")
                && lines() == 0);

        s = post(api, csrf, new JSONObject().put("action", "toggle").put("user", "pietro").put("version", vp).put("index", 0).put("off", true));
        check("switch: 200, disabled, and no token in the answer", s.status == 200 && f.crontab.get("pietro").startsWith(Cron.OFF_MARK)
                && !s.json().has("csrf_token"));
        check("  its line: who, whose crontab, which job, which way", FakeExchange.audit("CRON_JOB_SWITCHED")
                .equals(List.of("admin|user=pietro index=0 off=true|" + FakeExchange.IP)));
        s = post(api, csrf, new JSONObject().put("action", "toggle").put("user", "pietro").put("version", vp).put("index", 0).put("off", false));
        check("with the version read before: 409, said, and no line", s.status == 409 && s.json().getString("error")
                .equals(I18n.tr("server.cronJobs.changedMeanwhile", Map.of("user", "pietro"))) && FakeExchange.audit("CRON_JOB_SWITCHED").size() == 1);
        s = post(api, csrf, new JSONObject().put("action", "toggle").put("user", "pietro").put("version", v(f.crontab.get("pietro"))).put("index", 0).put("off", true));
        check("disabled again when it already is: 200, nothing to change, and no line", s.status == 200 && s.json().optBoolean("unchanged")
                && FakeExchange.audit("CRON_JOB_SWITCHED").size() == 1);
        s = post(api, csrf, new JSONObject().put("action", "toggle").put("user", "pietro").put("version", v(f.crontab.get("pietro"))).put("index", 0).put("off", false));
        check("switched on again with the same token: 200, and its line", s.status == 200 && !f.crontab.get("pietro").startsWith(Cron.OFF_MARK)
                && FakeExchange.audit("CRON_JOB_SWITCHED").get(1).equals("admin|user=pietro index=0 off=false|" + FakeExchange.IP));
        s = post(api, csrf, new JSONObject().put("action", "save").put("user", "pietro").put("version", v(f.crontab.get("pietro")))
                .put("job", job("30 5 * * *", "/usr/local/bin/backup --password=secret").put("description", "Backup")));
        check("a new job: 200, its line says new, never the command", s.status == 200 && f.crontab.get("pietro").contains("backup --password=secret")
                && FakeExchange.audit("CRON_JOB_SAVED").equals(List.of("admin|user=pietro new|" + FakeExchange.IP)));
        s = post(api, csrf, new JSONObject().put("action", "save").put("user", "pietro").put("version", v(f.crontab.get("pietro"))).put("index", 0)
                .put("job", job("0 5 * * *", "/usr/bin/true")));
        check("a job changed: 200, its line says which", s.status == 200 && f.crontab.get("pietro").startsWith("0 5 * * * /usr/bin/true\n")
                && FakeExchange.audit("CRON_JOB_SAVED").get(1).equals("admin|user=pietro index=0|" + FakeExchange.IP));
        s = post(api, csrf, new JSONObject().put("action", "save").put("user", "pietro").put("version", v(f.crontab.get("pietro"))).put("index", 0)
                .put("job", job("0 5 * * *", " /usr/bin/true")));
        check("a command with a space at its start: 400, said, nothing changed, no line", s.status == 400
                && s.json().getString("error").equals(I18n.tr("server.cronJobs.commandEdges"))
                && f.crontab.get("pietro").startsWith("0 5 * * * /usr/bin/true\n") && FakeExchange.audit("CRON_JOB_SAVED").size() == 2);
        s = post(api, csrf, new JSONObject().put("action", "variables").put("user", "pietro").put("version", v(f.crontab.get("pietro")))
                .put("variables", new JSONArray().put(new JSONObject().put("name", "MAILTO").put("value", "secret@example.com"))));
        check("the variables: 200, their line without the values", s.status == 200 && f.crontab.get("pietro").startsWith("MAILTO=secret@example.com\n")
                && FakeExchange.audit("CRON_VARIABLES_SAVED").equals(List.of("admin|user=pietro|" + FakeExchange.IP)));
        String before = f.crontab.get("pietro");
        s = post(api, csrf, new JSONObject().put("action", "text").put("user", "pietro").put("version", v(before)).put("text", "0 6 * * * /usr/bin/true\n"));
        check("the text by hand: 200, its line without the text", s.status == 200 && f.crontab.get("pietro").equals("0 6 * * * /usr/bin/true\n")
                && FakeExchange.audit("CRON_TEXT_SAVED").equals(List.of("admin|user=pietro|" + FakeExchange.IP)));
        s = FakeExchange.run(api, new FakeExchange("GET", "/cron_api?action=versions&user=pietro", null).withCookie());
        String file = s.json().getJSONArray("versions").getJSONObject(0).getString("file");
        s = post(api, csrf, new JSONObject().put("action", "restore").put("user", "pietro").put("version", v(f.crontab.get("pietro"))).put("file", file));
        check("a version put back: 200, its line names it", s.status == 200 && f.crontab.get("pietro").equals(before)
                && FakeExchange.audit("CRON_VERSION_RESTORED").equals(List.of("admin|user=pietro version=" + file + "|" + FakeExchange.IP)));
        s = post(api, csrf, new JSONObject().put("action", "run").put("user", "pietro").put("version", v(f.crontab.get("pietro"))).put("index", 1));
        String run = s.json().optString("id");
        check("run now: 202, its line says it started", s.status == 202 && s.json().getBoolean("finished")
                && FakeExchange.audit("CRON_JOB_RUN").equals(List.of("admin|user=pietro index=1 started=true|" + FakeExchange.IP)));
        f.brokenStart = "/usr/sbin/chroot: Permission denied";
        String[] answer = new String[1];
        String said;
        try {
            said = logged(() -> {
                try {
                    answer[0] = post(api, csrf, new JSONObject().put("action", "run").put("user", "pietro").put("version", v(f.crontab.get("pietro")))
                            .put("index", 1)).text();
                } catch (Exception e) {
                    answer[0] = String.valueOf(e);
                }
            });
        } finally {
            f.brokenStart = null;
        }
        check("a run that cannot start: its kind in the answer, its words in the panel's log, its line says not started",
                new JSONObject(answer[0]).getString("error").equals(I18n.tr("server.cronJobs.startFailed", Map.of("error", "IOException")))
                && !answer[0].contains("Permission denied") && said.contains("Permission denied")
                && FakeExchange.audit("CRON_JOB_RUN").get(1).equals("admin|user=pietro index=1 started=false|" + FakeExchange.IP));
        s = FakeExchange.run(api, new FakeExchange("GET", "/cron_api?action=run_status&id=" + run, null).withCookie());
        check("  its status, from the same session: 200", s.status == 200 && s.json().getString("id").equals(run));
        s = post(api, csrf, new JSONObject().put("action", "stop").put("id", run));
        check("stopped: 200, its line names the run by its start only", s.status == 200
                && FakeExchange.audit("CRON_RUN_STOPPED").equals(List.of("admin|run=" + run.substring(0, 12) + "|" + FakeExchange.IP)));
        s = post(api, csrf, new JSONObject().put("action", "stop").put("id", "0".repeat(32)));
        check("a run of no one's: 404, said, no line", s.status == 404 && s.json().getString("error").equals(I18n.tr("server.cronJobs.unknownRun"))
                && FakeExchange.audit("CRON_RUN_STOPPED").size() == 1);
        s = post(api, csrf, new JSONObject().put("action", "move").put("user", "pietro").put("version", v(f.crontab.get("pietro"))).put("index", 1));
        check("a job of no site moved: 400, said, and its line says it was not done", s.status == 400
                && s.json().getString("error").equals(I18n.tr("server.cronJobs.notToMove"))
                && FakeExchange.audit("CRON_MOVED_TO_SITE").equals(List.of("admin|from=pietro to= site= moved=0 success=false|" + FakeExchange.IP)));
        s = post(api, csrf, new JSONObject().put("action", "delete").put("user", "pietro").put("version", v(f.crontab.get("pietro"))).put("index", 1));
        check("deleted: 200, its line", s.status == 200 && FakeExchange.audit("CRON_JOB_DELETED").equals(List.of("admin|user=pietro index=1|" + FakeExchange.IP)));
        check("no line holds a command, a value or a description", !String.join("\n", allLines()).contains("secret")
                && !String.join("\n", allLines()).contains("/usr/bin/true"));
    }

    static FakeExchange post(CronApi api, String csrf, JSONObject body) throws Exception {
        return FakeExchange.run(api, new FakeExchange("POST", "/cron_api", body.toString()).withCookie().withToken(csrf));
    }

    /** Every line the cron page can write. */
    static List<String> allLines() throws Exception {
        List<String> all = new ArrayList<>();
        for (String action : List.of("CRON_JOB_SAVED", "CRON_JOB_SWITCHED", "CRON_JOB_DELETED", "CRON_VARIABLES_SAVED", "CRON_TEXT_SAVED",
                "CRON_VERSION_RESTORED", "CRON_JOB_RUN", "CRON_RUN_STOPPED", "CRON_MOVED_TO_SITE"))
            all.addAll(FakeExchange.audit(action));
        return all;
    }

    static int lines() throws Exception { return allLines().size(); }

    static String abbreviate(String s) { return s.length() > 70 ? s.substring(0, 67) + "..." : s; }

    /** The refusal of a value of another type than the page sends. */
    static String field(String name) { return I18n.tr("server.cronJobs.badField", Map.of("field", name)); }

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
