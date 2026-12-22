package org.daemoxcp.web.system;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.db.DatabaseManager;
import org.daemoxcp.web.webserver.SSLWebServer;
import org.daemoxcp.web.webserver.WebSessions;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.daemoxcp.web.handlers.system.CronApi;
import org.daemoxcp.web.webserver.SimplePage;

/**
 * A panel reduced to the Cron page, to look at it and use it in a real browser: real handlers
 * (the cron page and cron_api, with session and CSRF), real CronManagement, and instead of the FreeBSD
 * server a fake system with crontab in memory, a cron log and FreeBSD's /etc/crontab.
 * "Run now" really launches the command, with /bin/sh, without changing user.
 *
 * It is run from a folder containing "database/"; it writes the session cookie to cookie.txt:
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.CronTestServer 8765 /folder/cookie.txt
 * The browser test is tests/cron-browser-test.js.
 */
public class CronTestServer {

    static final String UA = "CronBrowserTest/1.0";

    static final class FakeSystem implements CronManagement.OsAccess {
        final Map<String, String> crontab = new TreeMap<>();
        final List<CronManagement.User> users = List.of(
                new CronManagement.User("root", 0, 0, "/root"),
                new CronManagement.User("daemon", 1, 1, "/root"),
                new CronManagement.User("www", 80, 80, "/nonexistent"),
                new CronManagement.User("pietro", 1001, 1001, "/home/pietro"));

        @Override public synchronized String read(String u) { return crontab.get(u); }
        @Override public synchronized void install(String u, String t) throws IOException {
            // Like crontab: it rejects the whole file if one line is wrong.
            List<Cron.Line> r = Cron.read(t, false);
            for (int k = 0; k < r.size(); k++)
                if (r.get(k).kind == Cron.Line.Kind.JOB && !r.get(k).job.errors.isEmpty())
                    throw new IOException("-:" + (k + 1) + ": bad minute\nerrors in crontab file, can't install.");
            crontab.put(u, t);
        }
        @Override public synchronized void remove(String u) { crontab.remove(u); }
        @Override public synchronized List<String> usersWithCrontab() { return new ArrayList<>(crontab.keySet()); }
        @Override public List<CronManagement.User> users() { return users; }
        @Override public List<String> groups(String u) { return "root".equals(u) ? List.of("0", "5") : List.of("80"); }
        @Override public String log() {
            return "Oct  2 03:30:00 web1 /usr/sbin/cron[71001]: (root) CMD (/usr/local/bin/backup-sites.sh)\n"
                 + "Oct  2 09:50:00 web1 /usr/sbin/cron[71523]: (www) CMD (/usr/local/bin/php /usr/local/www/site/wp-cron.php)\n"
                 + "Oct  2 10:00:00 web1 /usr/sbin/cron[71601]: (www) CMD (/usr/local/bin/php /usr/local/www/site/wp-cron.php)\n"
                 + "Oct  2 10:00:00 web1 /usr/sbin/cron[71602]: (root) CMD (newsyslog)\n";
        }
        @Override public Map<String, String> isSystem() {
            Map<String, String> m = new LinkedHashMap<>();
            m.put("/etc/crontab", "# /etc/crontab - root's crontab for FreeBSD\n#\nSHELL=/bin/sh\nPATH=/etc:/bin:/sbin:/usr/bin:/usr/sbin\n#\n"
                    + "#minute\thour\tmday\tmonth\twday\twho\tcommand\n#\n"
                    + "*/11\t*\t*\t*\t*\toperator /usr/libexec/save-entropy\n"
                    + "0\t*\t*\t*\t*\troot\tnewsyslog\n"
                    + "1\t3\t*\t*\t*\troot\tperiodic daily\n"
                    + "15\t4\t*\t*\t6\troot\tperiodic weekly\n"
                    + "30\t5\t1\t*\t*\troot\tperiodic monthly\n"
                    + "1,31\t0-5\t*\t*\t*\troot\tadjkerntz -a\n");
            return m;
        }
        @Override public Process start(List<String> argv, Map<String, String> env, Path folder) throws IOException {
            // What comes after chroot's "/" (env -i -C <folder> NAME=VALUE... <shell> -c <command>), without the change of user.
            ProcessBuilder pb = new ProcessBuilder(argv.subList(argv.indexOf("/") + 1, argv.size())).redirectErrorStream(true)
                    .directory(folder.toFile());
            pb.environment().clear();
            pb.environment().putAll(env);
            return pb.start();
        }
    }

    static void serveStatic(HttpExchange ex, Path root) throws IOException {
        Path f = root.resolve(ex.getRequestURI().getPath().substring(1)).normalize();
        if (!f.startsWith(root) || !Files.isRegularFile(f)) { ex.sendResponseHeaders(404, -1); ex.close(); return; }
        String n = f.getFileName().toString();
        String kind = n.endsWith(".css") ? "text/css" : n.endsWith(".js") ? "application/javascript"
                : n.endsWith(".woff2") ? "font/woff2" : n.endsWith(".ttf") ? "font/ttf" : "application/octet-stream";
        byte[] b = Files.readAllBytes(f);
        ex.getResponseHeaders().set("Content-Type", kind);
        ex.sendResponseHeaders(200, b.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(b); }
    }

    static void json(HttpExchange ex, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(200, b.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(b); }
    }

    public static void main(String[] a) throws Exception {
        int port = Integer.parseInt(a[0]);
        Path project = Path.of(a.length > 2 ? a[2] : ".").toAbsolutePath();
        // The cron clock starts from Saturday 3 October 2026, 10:00 UTC, and then runs: the dates
        // the test expects ("Next runs: Mon 05/10/2026 08:30") do not expire with the calendar.
        long offset = System.currentTimeMillis() - java.time.Instant.parse("2026-10-03T10:00:00Z").toEpochMilli();
        CronManagement.clock = () -> System.currentTimeMillis() - offset;
        CronManagement.zone = () -> java.time.ZoneOffset.UTC;
        PrintStream realOut = System.out;
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        Main.dbManager = new DatabaseManager();
        if (Main.dbManager.check_tables() < 2) { Main.dbManager.create_tables(); Main.dbManager.insert_data_default(); }
        Main.sessionsManager = new WebSessions();
        // The session belongs to a real administrator: the menu shows what their role may open.
        Main.dbManager.ensureAuthTablesExist();
        org.daemoxcp.web.security.AuthStore.migrate();
        if (org.daemoxcp.web.security.AuthStore.adminByUsername("admin").isEmpty()) org.daemoxcp.web.security.AuthStore.createAdmin("admin");
        String sid = (String) Main.sessionsManager.Add_Session(UA, "127.0.0.1")[1];
        Main.sessionsManager.setUsername(sid, "admin");
        String prefix;
        try (var rs = Main.dbManager.get_data_config()) { rs.next(); prefix = rs.getString("panel_sessions_prefix"); }

        FakeSystem s = new FakeSystem();
        // The descriptions and the commands are the ones tests/cron-browser-test.js looks for. "#[off] "
        // is the panel's mark of a disabled job (Cron.OFF_MARK).
        s.crontab.put("root", "MAILTO=admin@example.com\n"
                + "PATH=/sbin:/bin:/usr/sbin:/usr/bin:/usr/local/sbin:/usr/local/bin\n\n"
                + "#: Nightly backup of the sites\n30 3 * * * /usr/local/bin/backup-sites.sh\n"
                + "#: Certificate renewal\n0 4 * * 1 -n /usr/local/bin/certbot renew --quiet\n"
                + "#[off] */5 * * * * /usr/local/bin/check-disk.sh\n"
                + "@reboot /usr/local/bin/start-services.sh\n"
                + "0 0 * * * tar czf /backup/www-$(date +%Y%m%d).tgz /usr/local/www\n");
        // A job whose command is not there: "run now" shows exit code 127 (root's crontab is read-only, its jobs are not run).
        s.crontab.put("www", "#: WordPress cron\n*/10 * * * * /usr/local/bin/php /usr/local/www/site/wp-cron.php\n"
                + "#: Cache warm-up\n0 5 * * * /usr/local/bin/warm-cache.sh\n");
        CronManagement.os = s;
        CronManagement.versionsFolder = Files.createTempDirectory("cron-versions");
        CronManagement.zone = () -> ZoneId.of("Europe/Rome");

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        // With the language of each request, like Main (SSLWebServer.addContext).
        server.createContext("/cron", SSLWebServer.withLanguage(new SimplePage(org.daemoxcp.web.content.PanelContent::getCronHtml)));
        server.createContext("/cron_api", SSLWebServer.withLanguage(new CronApi()));
        Path resources = project.resolve("src/main/resources");
        server.createContext("/vendor/", ex -> serveStatic(ex, resources));
        server.createContext("/fa/", ex -> serveStatic(ex, resources));
        server.createContext("/assets/", ex -> serveStatic(ex, resources));   // the panel's own scripts and styles
        server.createContext("/stats", ex -> json(ex, "{\"success\":true,\"services\":{\"mysql\":true,\"nginx\":true,\"php\":true,\"kafka\":false}}"));
        server.createContext("/api/theme", ex -> json(ex, "{\"success\":true}"));
        // The restart strip on every page asks the restart's state (UPDATES-LIKE-MAIL.md stage 5): none needed, none
        // scheduled, as the panel answers on a server that is up to date.
        server.createContext("/system_api", ex -> json(ex, "{\"success\":true,\"state\":\"none\",\"scheduled\":false}"));
        // The language: the scripts' dictionary and the switch, the same as the panel's
        server.createContext("/i18n/", new org.daemoxcp.web.webserver.PageRenderer.Dictionary());
        server.createContext("/api/language", new org.daemoxcp.web.webserver.PageRenderer.LanguageApi());
        server.createContext("/logout", ex -> json(ex, "{\"success\":true}"));
        server.start();
        System.setOut(realOut);
        Files.writeString(Path.of(a[1]), prefix + "=" + sid);
        System.out.println("ready on http://127.0.0.1:" + port + "/cron");
    }
}
