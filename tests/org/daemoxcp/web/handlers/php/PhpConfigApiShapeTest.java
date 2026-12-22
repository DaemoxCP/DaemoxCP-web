package org.daemoxcp.web.handlers.php;

import org.daemoxcp.web.Main;
import org.daemoxcp.web.db.DatabaseManager;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.FakeExchange;
import org.daemoxcp.web.system.PhpTarget;
import org.daemoxcp.web.util.Shell;
import org.daemoxcp.web.webserver.WebSessions;
import org.json.JSONObject;

import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * /php_config_api in the pages' shape (PAGES-SHAPE.md section 13), through the real handler and a real session, on a
 * fake jail of PHP 8.5 (PhpPageTargetTest's: a temporary folder, its commands answered here). Until 06/12/2026 another
 * method got no answer, a session not valid an English "Unauthorized", the token came in the body and went back in every
 * answer, an unknown action was written back as it came with a 200, a refusal was a 200, an extension's name was
 * trimmed, a number taken for a text, a save without its text wrote an empty php.ini, a save whose PHP-FPM did not
 * restart said it had, and a failed extension's job put the exception's words on the page.
 *
 * Nothing runs on the machine: every command goes to the fake (PhpTarget.runner), the PHP asked for is the fake jail
 * (PhpConfigApi.targets) or none. The extension's job waits its turn in PackageQueue like the real one; with a list of an
 * interrupted job on the machine that part says SKIPPED.
 *
 * From a folder that links src/, with a database/ folder of its own:
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.handlers.php.PhpConfigApiShapeTest
 */
public class PhpConfigApiShapeTest {

    private static int failures = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failures++;
    }

    static boolean restartFails = false, pkgThrows = false;

    /** PhpPageTargetTest's fake jail, with a PHP-FPM that may not start again and a pkg that may throw. */
    static Shell.Result answer(Duration t, String... cmd) {
        String c = String.join(" ", cmd);
        if (restartFails && c.endsWith("php_fpm restart")) return new Shell.Result(1, "", false, List.of());
        if (pkgThrows && c.startsWith("/usr/sbin/pkg -j daemoxcp_php85 install"))
            throw new IllegalStateException("/usr/local/secret/words of pkg");
        return PhpPageTargetTest.answer(t, cmd);
    }

    static String csrf;

    /** What the page's handlers wrote in the panel's log while the test ran. */
    static final List<java.util.logging.LogRecord> LOGGED = new java.util.concurrent.CopyOnWriteArrayList<>();

    /** Whether the panel's log holds a failure whose own words contain words. */
    static boolean logged(String words) {
        return LOGGED.stream().anyMatch(r -> r.getThrown() != null && String.valueOf(r.getThrown().getMessage()).contains(words));
    }

    static FakeExchange get(String query) throws Exception {
        return FakeExchange.run(new PhpConfigApi(), new FakeExchange("GET", "/php_config_api?" + query, null).withCookie());
    }

    static FakeExchange post(JSONObject body) throws Exception {
        return post(body.toString(), csrf);
    }

    static FakeExchange post(String body, String token) throws Exception {
        FakeExchange e = new FakeExchange("POST", "/php_config_api", body).withCookie();
        if (token != null) e.withToken(token);
        return FakeExchange.run(new PhpConfigApi(), e);
    }

    static JSONObject change(String action) {
        return new JSONObject().put("action", action).put("phpTarget", "8.5");
    }

    static String error(FakeExchange e) {
        try { return e.json().optString("error"); } catch (Exception x) { return "(not JSON: " + e.text() + ")"; }
    }

    static String said(FakeExchange e) {
        return e.status + " " + e.text().substring(0, Math.min(160, e.text().length()));
    }

    static String ini(Path jail) throws Exception {
        return Files.readString(jail.resolve("usr/local/etc/php.ini"));
    }

    static String field(String name) {
        return I18n.tr("server.php.badField", Map.of("field", name));
    }

    public static void main(String[] args) throws Exception {
        PrintStream realOut = System.out;
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        Main.dbManager = new DatabaseManager();
        if (Main.dbManager.check_tables() < 2) { Main.dbManager.create_tables(); Main.dbManager.insert_data_default(); }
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
        csrf = Main.sessionsManager.getCsrfToken(sid);

        PhpConfigApi.LOGGER.addHandler(new java.util.logging.Handler() {
            @Override public void publish(java.util.logging.LogRecord r) { LOGGED.add(r); }
            @Override public void flush() { }
            @Override public void close() { }
        });
        Path root = Files.createTempDirectory("phpshape");
        PhpTarget.Runner keepR = PhpTarget.runner;
        PhpTarget.AsNobody keepN = PhpTarget.asNobody;
        var keepTargets = PhpConfigApi.targets;
        try {
            Path jail = PhpPageTargetTest.jail = Files.createDirectories(root.resolve("php85"));
            for (String d : List.of("usr/local/etc/php", "usr/local/etc/php-fpm.d", "usr/local/lib/php/20250926", "var/run", "var/log"))
                Files.createDirectories(jail.resolve(d));
            Files.writeString(jail.resolve("usr/local/etc/php.ini-production"), "memory_limit = 128M\nupload_max_filesize = 2M\n");
            Files.writeString(jail.resolve("usr/local/lib/php/20250926/mysqli.so"), "elf");
            Files.writeString(jail.resolve("var/run/php-fpm.pid"), "100\n");
            Files.writeString(jail.resolve("var/log/php_errors.log"), "one\ntwo\nthree\n");
            PhpTarget.runner = PhpConfigApiShapeTest::answer;
            PhpTarget.asNobody = (t, cmd) -> new Shell.Result(1, "the server's php asked: " + String.join(" ", cmd), false, List.of());
            PhpTarget fake = PhpTarget.forTest("8.5", "8.5", jail, "daemoxcp_php85");
            PhpConfigApi.targets = id -> id.equals("8.5") ? fake : null;

            failures();
            frame();
            reads(jail);
            changes(jail);
            extension(jail);
            jobs();
        } finally {
            PhpTarget.runner = keepR;
            PhpTarget.asNobody = keepN;
            PhpConfigApi.targets = keepTargets;
            try (Stream<Path> s = Files.walk(root)) { for (Path q : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(q); }
        }
        System.out.println(failures == 0 ? "\nALL OK" : "\n" + failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    static void failures() {
        System.out.println("== A failure said by its kind");
        String said = PhpConfigApi.failed("A test's step", new java.io.IOException("/var/secret/folder: Permission denied"));
        check("on the page: its kind only (" + said + ")", said.equals(I18n.tr("server.common.failedKind", Map.of("kind", "IOException")))
                && !said.contains("secret"));
        check("  its words in the panel's log", logged("/var/secret/folder: Permission denied"));
    }

    static void frame() throws Exception {
        System.out.println("\n== The frame: session, method, token, body");
        String info = "action=info&phpTarget=8.5";
        FakeExchange s = FakeExchange.run(new PhpConfigApi(), new FakeExchange("GET", "/php_config_api?" + info, null));
        check("without a session: 401, in the panel's language (" + error(s) + ")", s.status == 401
                && !error(s).isEmpty() && !"Unauthorized".equals(error(s)));
        FakeExchange otherHost = new FakeExchange("GET", "/php_config_api?" + info, null).withCookie();
        otherHost.requestHeaders.set("Host", "evil.example");
        s = FakeExchange.run(new PhpConfigApi(), otherHost);
        check("another Host: closed with no answer", s.closed && s.status < 0);
        s = FakeExchange.run(new PhpConfigApi(), new FakeExchange("PUT", "/php_config_api", "{}").withCookie().withToken(csrf));
        check("PUT: 405 with Allow GET, POST (" + error(s) + ")", s.status == 405
                && "GET, POST".equals(s.responseHeaders.getFirst("Allow")) && error(s).equals(I18n.tr("server.common.methodNotAllowed")));
        String restart = change("restart_fpm").toString();
        s = post(restart, null);
        check("a change without the token: 403", s.status == 403);
        s = post(restart, "wrong");
        check("a wrong token: 403", s.status == 403);
        s = post(new JSONObject(restart).put("csrf_token", csrf).toString(), null);
        check("the token in the body, as until 06/12/2026: 403", s.status == 403);
        String big = "{\"action\":\"validate\",\"content\":\"" + "a".repeat(1_000_001) + "\"}";
        s = post(big, csrf);
        check("a body over a million bytes: 413", s.status == 413);
        s = post(big, null);
        check("  the same body without the token: 403, the token looked at before the body", s.status == 403);
        s = post("{\"action\":\"validate\",\"content\":\"" + "; a\\n".repeat(190_000) + "\"}", csrf);
        check("a php.ini of 950 kB: answered (" + s.status + ")", s.status == 200);
        s = post("not json", csrf);
        check("a body that is not JSON: 400", s.status == 400);
    }

    static void reads(Path jail) throws Exception {
        System.out.println("\n== The readings (GET)");
        String unknown = I18n.tr("server.common.unknownRequest");
        FakeExchange s = get("action=format_disk%3Cb%3E");
        check("an action of no one's: 400, not written back (" + error(s) + ")", s.status == 400 && error(s).equals(unknown)
                && !s.text().contains("format_disk"));
        s = get("phpTarget=8.5");
        check("no action: 400", s.status == 400 && error(s).equals(unknown));
        s = get("action=save_ini&phpTarget=8.5&content=x");
        check("a change asked with GET: 400, nothing changed (" + error(s) + ")", s.status == 400 && !Files.exists(jail.resolve("usr/local/etc/php.ini")));
        s = get("action=info&phpTarget=9.9");
        check("a PHP not there: 404, said (" + error(s) + ")", s.status == 404 && error(s).equals(I18n.tr("server.php.noTarget")));
        s = get("action=info&phpTarget=8%2E5");
        check("info, the target's id read decoded (8%2E5 is 8.5): 200, its version", s.status == 200 && s.json().optBoolean("success")
                && "8.5".equals(s.json().optString("phpTarget")) && "8.5.13".equals(s.json().optString("version"))
                && "application/json; charset=utf-8".equalsIgnoreCase(s.responseHeaders.getFirst("Content-Type"))
                && "no-store".equals(s.responseHeaders.getFirst("Cache-Control")));
        check("  no token in the answer", !s.text().contains(csrf) && !s.json().has("csrf_token"));
        s = get("action=get_ini&phpTarget=8.5");
        check("get_ini: php.ini made from the jail's template", s.status == 200 && s.json().optString("content").contains("memory_limit = 128M"));
        s = get("action=get_www_conf&phpTarget=8.5");
        check("get_www_conf in a jail: no pool, said", s.status == 200 && s.json().optBoolean("noPool"));
        s = get("action=error_log&phpTarget=8.5&lines=2");
        check("error_log, 2 lines: the last two", s.status == 200 && s.json().getJSONArray("log").length() == 2
                && s.json().getJSONArray("log").getString(1).equals("three"));
        for (String bad : List.of("abc", "-5", "0", "%202", "2%20", "1e3", "12345678", "")) {
            s = get("action=error_log&phpTarget=8.5&lines=" + bad);
            check("lines=" + bad + ": 400, said (" + error(s) + ")", s.status == 400 && error(s).equals(I18n.tr("server.php.badLines")));
        }
        s = get("action=error_log&phpTarget=8.5&lines=9999999");
        check("lines=9999999: answered, cut to the bound (" + s.json().optInt("lines_requested") + ")", s.status == 200
                && s.json().optInt("lines_requested") > 0 && s.json().optInt("lines_requested") < 9999999);
    }

    static void changes(Path jail) throws Exception {
        System.out.println("\n== The changes (POST)");
        String unknown = I18n.tr("server.common.unknownRequest");
        FakeExchange s = post(new JSONObject().put("action", 5));
        check("an action that is a number: 400", s.status == 400 && error(s).equals(unknown));
        s = post(new JSONObject().put("action", "format_disk"));
        check("an action of no one's: 400, not written back", s.status == 400 && error(s).equals(unknown) && !s.text().contains("format_disk"));
        s = post(change("get_ini"));
        check("a reading asked with POST: 400", s.status == 400 && error(s).equals(unknown));
        s = post(change("restart_fpm").put("phpTarget", "9.9"));
        check("a PHP not there: 404", s.status == 404 && error(s).equals(I18n.tr("server.php.noTarget")));
        s = post(change("restart_fpm").put("phpTarget", 85));
        check("a target that is a number: 400 by its name (" + error(s) + ")", s.status == 400 && error(s).equals(field("phpTarget")));

        // php.ini made from the template by the reading above: 128M.
        String before = ini(jail);
        s = post(change("save_ini"));
        check("save_ini without its text: 400 (" + error(s) + "), php.ini as it was", s.status == 400 && error(s).equals(field("content")) && ini(jail).equals(before));
        s = post(change("save_ini").put("content", "   \n"));
        check("save_ini with a blank text: 400, said (" + error(s) + "), never an empty php.ini", s.status == 400
                && error(s).equals(I18n.tr("server.php.emptyNotSaved")) && ini(jail).equals(before));
        s = post(change("save_ini").put("content", 5));
        check("save_ini with a number: 400", s.status == 400 && error(s).equals(field("content")) && ini(jail).equals(before));
        int lines = FakeExchange.audit("PHP_SAVE_INI").size();
        s = post(change("save_ini").put("content", "memory_limit = 64M\nextension=imagick\n"));
        List<String> audit = FakeExchange.audit("PHP_SAVE_INI");
        check("an extension the jail does not have: 400, said (" + said(s) + "), php.ini as it was", s.status == 400
                && !s.json().optBoolean("success", true) && !error(s).isEmpty() && ini(jail).equals(before));
        check("  in the audit log with its outcome: " + (audit.size() > lines ? audit.get(audit.size() - 1) : "nothing"),
                audit.size() == lines + 1 && audit.get(audit.size() - 1).startsWith("admin|php=8.5 success=false"));
        s = post(change("save_ini").put("content", "memory_limit = 256M\nextension=mysqli\n"));
        audit = FakeExchange.audit("PHP_SAVE_INI");
        check("a good php.ini: 200, saved and PHP-FPM restarted (" + said(s) + ")", s.status == 200
                && s.json().optString("message").equals(I18n.tr("server.php.savedRestarted")) && ini(jail).contains("256M"));
        check("  in the audit log: " + audit.get(audit.size() - 1), audit.size() == lines + 2
                && audit.get(audit.size() - 1).equals("admin|php=8.5 success=true|" + FakeExchange.IP));
        restartFails = true;
        s = post(change("save_ini").put("content", "memory_limit = 512M\nextension=mysqli\n"));
        restartFails = false;
        check("saved but PHP-FPM did not start again: 500, said so (" + said(s) + "), the file saved", s.status == 500
                && error(s).equals(I18n.tr("server.php.savedNotRestarted")) && ini(jail).contains("512M"));
        audit = FakeExchange.audit("PHP_SAVE_INI");
        check("  in the audit log as not done", audit.get(audit.size() - 1).startsWith("admin|php=8.5 success=false"));

        s = post(change("save_params").put("params", "x"));
        check("save_params with params not an object: 400 (" + error(s) + ")", s.status == 400 && error(s).equals(field("params")));
        s = post(change("save_params"));
        check("save_params without params: 400", s.status == 400 && error(s).equals(field("params")));
        before = ini(jail);
        s = post(change("save_params").put("params", new JSONObject().put("memory_limit", 512)));
        check("a setting that is a number: 400, php.ini as it was (" + said(s) + ")", s.status == 400 && ini(jail).equals(before));
        s = post(change("save_params").put("params", new JSONObject().put("upload_max_filesize", "64M")));
        check("a good setting: 200 (" + said(s) + ")", s.status == 200 && ini(jail).contains("upload_max_filesize = 64M"));

        s = post(change("save_www_conf").put("content", "[www]\n"));
        check("a pool in a jail: 409, said (" + said(s) + ")", s.status == 409 && error(s).equals(I18n.tr("server.php.noWwwInJail"))
                && !Files.exists(jail.resolve("usr/local/etc/php-fpm.d/www.conf")));

        s = post(change("restore_backup"));
        check("restore_backup without a copy's name: 400", s.status == 400 && error(s).equals(field("backup_file")));
        s = post(change("restore_backup").put("backup_file", "php.ini.backup.1").put("file_type", "evil"));
        check("restore_backup of a kind of no one's: 400", s.status == 400 && error(s).equals(field("file_type")));
        s = post(change("restore_backup").put("backup_file", "../../etc/master.passwd"));
        check("a name not of a copy: 404 (" + said(s) + ")", s.status == 404);
        String copy;
        try (Stream<Path> l = Files.list(jail.resolve("usr/local/etc"))) {
            copy = l.map(p -> p.getFileName().toString()).filter(n -> n.startsWith("php.ini.backup.")).sorted().findFirst().orElse("none");
        }
        s = post(change("restore_backup").put("backup_file", copy));
        check("a copy restored: 200 (" + said(s) + ")", s.status == 200 && s.json().optString("message").equals(I18n.tr("server.php.restored")));
        audit = FakeExchange.audit("PHP_RESTORE_BACKUP");
        check("  in the audit log with the copy's name", !audit.isEmpty() && audit.get(audit.size() - 1).startsWith("admin|php=8.5 file=" + copy + " success=true"));

        restartFails = true;
        s = post(change("restart_fpm"));
        restartFails = false;
        check("a restart that fails: 500, said (" + said(s) + ")", s.status == 500 && error(s).equals(I18n.tr("server.php.restartFailed")));
        s = post(change("restart_fpm"));
        check("a restart: 200", s.status == 200 && s.json().optString("message").equals(I18n.tr("server.php.restarted")));
        s = post(change("clear_error_log"));
        check("the error log emptied: 200", s.status == 200 && Files.readString(jail.resolve("var/log/php_errors.log")).isEmpty());

        s = post(new JSONObject().put("action", "validate"));
        check("validate without a text: 400", s.status == 400 && error(s).equals(field("content")));
        s = post(new JSONObject().put("action", "validate").put("content", "memory_limit = 1G\n"));
        check("validate: 200 with its verdict", s.status == 200 && s.json().has("valid"));
        s = post(new JSONObject().put("action", "validate_security").put("content", "display_errors = On\n"));
        check("validate_security: 200 with its warnings", s.status == 200 && s.json().has("warnings"));
        // The package turn held by the test meanwhile: were the confirmation not checked, the removal would find the turn
        // taken (409) and start nothing on this machine.
        String held = org.daemoxcp.web.system.PackageQueue.take("php-shape-test", "PhpConfigApiShapeTest");
        try {
        s = post(new JSONObject().put("action", "host_php_remove"));
        check("the server's PHP removed without REMOVE: 400, said", s.status == 400 && error(s).equals(I18n.tr("server.common.confirmMissing")));
        s = post(new JSONObject().put("action", "host_php_remove").put("confirm", "remove"));
        check("  with remove in small letters: 400", s.status == 400 && error(s).equals(I18n.tr("server.common.confirmMissing")));
        } finally {
            if (held == null) org.daemoxcp.web.system.PackageQueue.release("php-shape-test");
        }
        s = post(new JSONObject().put("action", "jail_remove").put("phpVersion", "evil;id"));
        check("a jail removed by a version that is no version: 400, the status not in the body (" + said(s) + ")", s.status == 400
                && !s.json().optBoolean("success", true) && !s.json().has("status") && !error(s).isEmpty());
    }

    static void extension(Path jail) throws Exception {
        System.out.println("\n== An extension");
        FakeExchange s = post(change("install_extension"));
        check("without its name: 400", s.status == 400 && error(s).equals(field("ext")));
        s = post(change("install_extension").put("ext", 5));
        check("a name that is a number: 400", s.status == 400 && error(s).equals(field("ext")));
        s = post(change("install_extension").put("ext", " gd"));
        check("\" gd\": 400, never trimmed (" + error(s) + ")", s.status == 400 && error(s).equals(I18n.tr("server.php.ext.notAllowedName")));
        s = post(change("install_extension").put("ext", "evil<b>"));
        check("one not on the list: 400, the name not written back", s.status == 400 && !s.text().contains("evil"));
        if (org.daemoxcp.web.system.PackageQueue.statePresent()) {
            System.out.println("  SKIPPED  the extension's job: a list of an interrupted job is on this machine");
            return;
        }
        pkgThrows = true;
        try {
            s = post(change("install_extension").put("ext", "gd"));
            String id = s.status == 200 ? s.json().optString("jobId") : "";
            check("gd: 200, its job (" + said(s) + ")", s.status == 200 && !id.isEmpty());
            JSONObject job = null;
            for (int i = 0; i < 200; i++) {
                FakeExchange st = post(new JSONObject().put("action", "install_extension_status").put("jobId", id));
                if (st.status == 200 && !List.of("pending", "running").contains(st.json().getJSONObject("job").optString("status"))) {
                    job = st.json().getJSONObject("job");
                    break;
                }
                Thread.sleep(50);
            }
            String text = job == null ? "(still running)" : job.toString();
            check("a pkg that throws: the job ended in error, said by its kind (" + (job == null ? text : job.optString("errorMessage")) + ")",
                    job != null && "error".equals(job.optString("status")) && !job.optString("errorMessage").isEmpty());
            check("  pkg's words nowhere on the page, in the panel's log", !text.contains("secret") && logged("/usr/local/secret/words of pkg"));
            List<String> audit = FakeExchange.audit("PHP_EXTENSION_INSTALLED");
            check("  in the audit log as not done: " + (audit.isEmpty() ? "nothing" : audit.get(audit.size() - 1)),
                    !audit.isEmpty() && audit.get(audit.size() - 1).startsWith("admin|php=8.5 ext=gd success=false"));
        } finally {
            pkgThrows = false;
        }
    }

    static void jobs() throws Exception {
        System.out.println("\n== Jobs not there");
        FakeExchange s = post(new JSONObject().put("action", "install_extension_status").put("jobId", "gone"));
        check("an extension's job not there: 404, said", s.status == 404 && error(s).equals(I18n.tr("server.php.ext.noJob")));
        s = post(new JSONObject().put("action", "jail_job_status").put("jobId", "gone"));
        check("a jail's job not there: 404, the status not in the body (" + said(s) + ")", s.status == 404 && !s.json().has("status")
                && !error(s).isEmpty());
        s = post(new JSONObject().put("action", "jail_job_status").put("jobId", 5));
        check("a job's id that is a number: 400", s.status == 400 && error(s).equals(field("jobId")));
    }
}
