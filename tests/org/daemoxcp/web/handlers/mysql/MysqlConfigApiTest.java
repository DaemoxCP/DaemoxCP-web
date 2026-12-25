package org.daemoxcp.web.handlers.mysql;

import org.daemoxcp.web.Main;
import org.daemoxcp.web.db.DatabaseManager;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.FakeExchange;
import org.daemoxcp.web.webserver.WebSessions;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * The MySQL settings page (/mysql_config_api) in the pages' shape (PAGES-SHAPE.md), with the real handler: another
 * method 405 with the methods allowed, the session's token in the X-CSRF-Token header and never in the body or an
 * answer, the body bounded, every value refused rather than trimmed or skipped (rule r4), a refusal
 * {"success": false, "error": text} with its status, a failure said by MySQL's error number or the exception's kind and
 * never by its words or a path (r19), and every change in the audit log with the session's administrator and the
 * request's address (r22).
 *
 * <p>my.cnf and its backups are a temporary folder's (MysqlConfigApi.myCnfPath, backupFolder); MySQL's restart and
 * reload, and pf, are replaced (restarter, reloader, pfFollows), while its check of a new my.cnf (mysqld
 * --validate-config, MysqlConfigChange) is the real one: MySQL, which other tests use at the same time, is never
 * restarted and none of its settings changed (a parameter is set to the value it has). The reads ask the VM's MySQL as
 * root (PANEL_SECRETS, copied into this folder's config/); the process killed is this test's own connection.
 *
 * Run it as root from an empty folder containing "database/" (the SQLite path is relative):
 *   (D=$(mktemp -d) && mkdir $D/database && cd $D && PANEL_SECRETS=/home/panel/config/panel-secrets.properties java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.handlers.mysql.MysqlConfigApiTest)
 */
public class MysqlConfigApiTest {

    private static int failed = 0;
    static final PrintStream OUT = System.out;
    static final MysqlConfigApi API = new MysqlConfigApi();
    static String csrf;
    static Path folder, cnf, backups;
    static final AtomicInteger restarts = new AtomicInteger(), reloads = new AtomicInteger(), pf = new AtomicInteger();
    static volatile boolean restartWorks = true, reloadWorks = true;
    /** How many of the next restarts end with MySQL not answering: 1 is a my.cnf MySQL does not start with. */
    static final AtomicInteger notStarting = new AtomicInteger();
    /** The list's "everyone", faked (MysqlClients is never touched here), whether setting it works, and the order of things. */
    static volatile boolean everyone = false, everyoneSaves = true;
    static final List<String> events = java.util.Collections.synchronizedList(new ArrayList<>());

    static void check(String what, boolean ok) {
        OUT.println((ok ? "  OK   " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static FakeExchange call(String method, String query, String body, String token) throws Exception {
        FakeExchange ex = new FakeExchange(method, "/mysql_config_api" + query, body).withCookie();
        if (token != null) ex.withToken(token);
        return FakeExchange.run(API, ex);
    }

    static FakeExchange get(String query) throws Exception {
        return call("GET", query, null, null);
    }

    static FakeExchange post(JSONObject body) throws Exception {
        return call("POST", "", body.toString(), csrf);
    }

    static JSONObject json(FakeExchange ex) {
        try {
            return ex.json();
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    static String tr(String key) {
        return I18n.tr(key);
    }

    static String tr(String key, Map<String, ?> params) {
        return I18n.tr(key, params);
    }

    /** A refusal in the pages' shape: the status, {"success": false, "error": text} and nothing else, JSON never kept. */
    static boolean refused(FakeExchange ex, int status, String text) {
        JSONObject r = json(ex);
        return ex.status == status && r.length() == 2 && !r.optBoolean("success", true) && r.optString("error").equals(text)
                && "application/json; charset=utf-8".equals(ex.responseHeaders.getFirst("Content-Type"))
                && "no-store".equals(ex.responseHeaders.getFirst("Cache-Control"));
    }

    /** An answer of 200 in the pages' shape, the token never in it. */
    static boolean answered(FakeExchange ex) {
        return ex.status == 200 && "application/json; charset=utf-8".equals(ex.responseHeaders.getFirst("Content-Type"))
                && "no-store".equals(ex.responseHeaders.getFirst("Cache-Control")) && !ex.text().contains("csrf_token")
                && !ex.text().contains(csrf);
    }

    /** Nothing of the server's in an answer (rule r19): no folder of the test's, no exception's words. */
    static boolean clean(FakeExchange ex) {
        String t = ex.text();
        return !t.contains(folder.toString()) && !t.contains("/var/tmp") && !t.contains("Exception:") && !t.contains("Access denied")
                && !t.contains("\tat ") && !t.contains("Is a directory");
    }

    static List<String> audit(String action) throws Exception {
        return FakeExchange.audit(action);
    }

    static String last(String action) throws Exception {
        List<String> all = audit(action);
        return all.isEmpty() ? "" : all.get(all.size() - 1);
    }

    /** Every line of the audit log, to see that a refusal wrote none. */
    static int lines() throws Exception {
        try (Statement st = Main.dbManager.get_connection().createStatement(); ResultSet r = st.executeQuery("SELECT COUNT(*) FROM audit_log")) {
            return r.getInt(1);
        }
    }

    static String hash(Path p) throws Exception {
        if (!Files.isRegularFile(p)) return "none";
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(p)));
    }

    static List<String> backupNames() throws Exception {
        List<String> out = new ArrayList<>();
        if (!Files.isDirectory(backups)) return out;
        try (var s = Files.list(backups)) {
            for (Path p : s.toList()) out.add(p.getFileName().toString());
        }
        out.sort(null);
        return out;
    }

    /** The copies of my.cnf given to mysqld that are in the folder now. */
    static List<String> checks(Path folder) throws Exception {
        try (Stream<Path> s = Files.list(folder)) {
            return s.map(f -> f.getFileName().toString()).filter(n -> n.endsWith(".check")).sorted().toList();
        }
    }

    /** The state that a refusal must leave as it was: my.cnf, its backups, the audit log, the restarts, pf. */
    static String state() throws Exception {
        return hash(cnf) + "|" + backupNames() + "|" + lines() + "|" + restarts.get() + "|" + reloads.get() + "|" + pf.get();
    }

    /** A backup's name: the time in UTC, "-2" and so on for a second one in the same second (MysqlConfigApi.createBackup). */
    static boolean isBackup(String name) {
        return name.matches("my\\.cnf\\.[0-9]{8}_[0-9]{6}Z(-[0-9]{1,3})?\\.bak");
    }

    /** The newest backup's name, the one an action has just made. */
    static String newest(List<String> before) throws Exception {
        List<String> now = backupNames();
        now.removeAll(before);
        return now.size() == 1 ? now.get(0) : "?" + now;
    }

    static Connection root() throws Exception {
        return org.daemoxcp.web.db.MysqlLocal.root(org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword(), "");
    }

    static String global(String name) throws Exception {
        try (Connection c = root(); Statement st = c.createStatement(); ResultSet r = st.executeQuery("SHOW GLOBAL VARIABLES LIKE '" + name + "'")) {
            return r.next() ? r.getString(2) : "";
        }
    }

    public static void main(String[] args) throws Exception {
        I18n.setCurrent("en");
        PrintStream realOut = System.out;
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        Main.dbManager = new DatabaseManager();
        if (Main.dbManager.check_tables() < 2) { Main.dbManager.create_tables(); Main.dbManager.insert_data_default(); }
        FakeExchange.auditTable();
        Main.sessionsManager = new WebSessions();
        String sid = (String) Main.sessionsManager.Add_Session(FakeExchange.UA, FakeExchange.IP)[1];
        Main.sessionsManager.setUsername(sid, "Admin");
        String prefix;
        try (var rs = Main.dbManager.get_data_config()) { rs.next(); prefix = rs.getString("panel_sessions_prefix"); }
        System.setOut(realOut);
        FakeExchange.cookie = prefix + "=" + sid;
        csrf = Main.sessionsManager.getCsrfToken(sid);

        String secrets = System.getenv("PANEL_SECRETS");
        check("PANEL_SECRETS given (the panel's secrets file: the reads ask the VM's MySQL)", secrets != null && !secrets.isEmpty());
        if (secrets == null || secrets.isEmpty()) end();
        Path config = Path.of("config");
        Files.createDirectories(config, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Files.copy(Path.of(secrets), config.resolve("panel-secrets.properties"), StandardCopyOption.REPLACE_EXISTING);
        Files.setPosixFilePermissions(config.resolve("panel-secrets.properties"), PosixFilePermissions.fromString("rw-------"));

        folder = Files.createTempDirectory("mysql-config-api");
        // Crossed by mysql (the slow log's folder is inside), read by no one else.
        Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwx--x--x"));
        cnf = folder.resolve("my.cnf");
        backups = folder.resolve("backups");
        MysqlConfigApi.myCnfPath = cnf.toString();
        MysqlConfigApi.backupFolder = backups.toString();
        MysqlConfigApi.restarter = () -> { restarts.incrementAndGet(); events.add("restart"); return notStarting.getAndUpdate(n -> n > 0 ? n - 1 : 0) == 0 && restartWorks; };
        MysqlConfigApi.everyoneNow = () -> everyone;
        MysqlConfigApi.everyoneSet = b -> {
            events.add("everyone=" + b);
            if (!everyoneSaves) return new JSONObject().put("success", false);
            boolean changed = everyone != b;
            everyone = b;
            return new JSONObject().put("success", true).put("changed", changed);
        };
        MysqlConfigApi.tlsChoices = () -> new JSONObject().put("sslMode", "required").put("requireClient", 1);
        MysqlConfigApi.reloader = () -> { reloads.incrementAndGet(); return reloadWorks; };
        MysqlConfigApi.pfFollows = pf::incrementAndGet;
        try {
            frame();
            reads();
            params();
            mycnf();
            remote();
            remoteAccess();
            kafka();
            kill();
            slowLog();
            backupNamesMade();
            restartReload();
            restore();
            failures(config.resolve("panel-secrets.properties"));
            sources();
            workPart();
        } finally {
            deleteTree(folder);
        }
        end();
    }

    static void end() {
        OUT.println();
        OUT.println(failed == 0 ? "ALL GREEN" : failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static void frame() throws Exception {
        OUT.println("\n== The frame: session, method, token, body, action ==");
        FakeExchange none = FakeExchange.run(API, new FakeExchange("GET", "/mysql_config_api?action=info", null));
        check("without a session: 401, in the panel's language", refused(none, 401, tr("server.common.unauthorized")));
        FakeExchange put = call("PUT", "", "{}", csrf);
        check("another method: 405 with the methods allowed (" + put.responseHeaders.getFirst("Allow") + ")",
                refused(put, 405, tr("server.common.methodNotAllowed")) && "GET, POST".equals(put.responseHeaders.getFirst("Allow")));
        String before = state();
        FakeExchange noToken = call("POST", "", new JSONObject().put("action", "restart").toString(), null);
        FakeExchange wrong = call("POST", "", new JSONObject().put("action", "restart").toString(), "x" + csrf);
        FakeExchange inBody = call("POST", "", new JSONObject().put("action", "restart").put("csrf_token", csrf).toString(), null);
        check("a change without the token, with another, or with the token in the body (until 06/12/2026 the only place): 403,"
                + " MySQL not restarted", refused(noToken, 403, tr("server.common.invalidToken")) && refused(wrong, 403, tr("server.common.invalidToken"))
                && refused(inBody, 403, tr("server.common.invalidToken")) && state().equals(before));
        // The bound written here, never read from the class: a bound raised there would raise it here too.
        FakeExchange big = post(new JSONObject().put("action", "save_mycnf").put("content", "#".repeat(256 * 1024)));
        check("a body beyond 256 KiB: 413, never read further, nothing written",
                refused(big, 413, tr("server.common.tooLarge")) && state().equals(before));
        FakeExchange notJson = call("POST", "", "action=restart", csrf);
        check("a body that is not JSON: 400", refused(notJson, 400, tr("server.common.badRequest")) && state().equals(before));
        check("a reading without an action, or with two: 400, \"reload the page\"",
                refused(get(""), 400, tr("server.common.unknownRequest")) && refused(get("?action=info&action=processlist"), 400, tr("server.common.unknownRequest")));
        check("a reading of an action that is not one: 400, the action named",
                refused(get("?action=nope"), 400, tr("server.common.unknownAction", Map.of("action", "nope"))));
        check("a change that is not one: 400, its name only when it is a name (\"DROP;x\": ?)",
                refused(post(new JSONObject().put("action", "drop_all")), 400, tr("server.common.unknownAction", Map.of("action", "drop_all")))
                && refused(post(new JSONObject().put("action", "DROP;x")), 400, tr("server.common.unknownAction", Map.of("action", "?")))
                && refused(post(new JSONObject()), 400, tr("server.common.unknownAction", Map.of("action", "?"))) && state().equals(before));
    }

    static void reads() throws Exception {
        OUT.println("\n== The readings, from the VM's MySQL ==");
        FakeExchange info = get("?action=info");
        check("info: MySQL running, its version (" + json(info).optString("version") + ")",
                answered(info) && json(info).optBoolean("running") && !json(info).optString("version").isEmpty());
        FakeExchange params = get("?action=get_params");
        check("the quick parameters, max_connections among them (" + json(params).optJSONObject("params") + ")",
                answered(params) && json(params).getJSONObject("params").has("max_connections"));
        check("the variables and the status",
                json(get("?action=variables")).getJSONObject("variables").has("version") && json(get("?action=status")).getJSONObject("status").has("Uptime"));
        try (Connection c = root(); Statement st = c.createStatement(); ResultSet r = st.executeQuery("SELECT CONNECTION_ID()")) {
            r.next();
            long id = r.getLong(1);
            JSONArray list = json(get("?action=processlist")).getJSONArray("processes");
            boolean found = false;
            for (int i = 0; i < list.length(); i++) found |= list.getJSONObject(i).getLong("Id") == id;
            check("the process list, this test's own connection in it (" + id + ")", found);
        }
        check("Kafka's parameters and the security check",
                json(get("?action=kafka_check")).getJSONObject("params").getJSONObject("binlog_format").has("value")
                && json(get("?action=security_check")).getJSONArray("checks").length() > 0);
        FakeExchange slow = get("?action=slow_log&lines=10");
        check("the slow log, ten lines", answered(slow) && json(slow).optBoolean("success"));
        check("  a number of lines that is not one (abc, 6 digits, empty): 400, never read as a number (it answered 500)",
                refused(get("?action=slow_log&lines=abc"), 400, tr("server.common.badRequest"))
                && refused(get("?action=slow_log&lines=123456"), 400, tr("server.common.badRequest"))
                && refused(get("?action=slow_log&lines="), 400, tr("server.common.badRequest"))
                && refused(get("?action=slow_log&lines=%2010"), 400, tr("server.common.badRequest")));
        FakeExchange noCnf = get("?action=get_mycnf");
        check("my.cnf that is not there: 404, its folder never said", refused(noCnf, 404, tr("server.mysqlConf.noMycnf")) && clean(noCnf));
        Files.writeString(cnf, "[mysqld]\nmax_connections = 151\n");
        check("  my.cnf read as it is", json(get("?action=get_mycnf")).optString("content").equals("[mysqld]\nmax_connections = 151\n"));
        FakeExchange list = get("?action=backups");
        check("no backups yet: an empty list", answered(list) && json(list).getJSONArray("backups").isEmpty());
    }

    static void params() throws Exception {
        OUT.println("\n== The quick parameters ==");
        String current = global("max_connections");
        List<String> names = backupNames();
        int lines = audit("MYSQL_PARAMS_SAVED").size();
        FakeExchange saved = post(new JSONObject().put("action", "save_params").put("params", new JSONObject().put("max_connections", current)));
        String backup = newest(names);
        check("max_connections at the value it has (" + current + "): saved in my.cnf, set in MySQL, a backup of the text before",
                answered(saved) && json(saved).optBoolean("success") && Files.readString(cnf).contains("max_connections = " + current)
                && global("max_connections").equals(current) && isBackup(backup)
                && Files.readString(backups.resolve(backup)).equals("[mysqld]\nmax_connections = 151\n"));
        check("  its line: who, which parameter, which backup (" + last("MYSQL_PARAMS_SAVED") + ")",
                audit("MYSQL_PARAMS_SAVED").size() == lines + 1
                && last("MYSQL_PARAMS_SAVED").equals("Admin|max_connections=" + current + " backup=" + backup + "|" + FakeExchange.IP));
        names = backupNames();
        int r0 = restarts.get();
        // The copies mysqld reads, as a panel stopped in the middle of a check leaves them: one old, one of a check in progress.
        Path left = Files.writeString(cnf.resolveSibling(".my.cnf.1234567890.check"), "[mysqld]\n");
        Files.setLastModifiedTime(left, FileTime.from(Instant.now().minus(Duration.ofMinutes(11))));
        Path inUse = Files.writeString(cnf.resolveSibling(".my.cnf.987.check"), "[mysqld]\n");
        FakeExchange restarted = post(new JSONObject().put("action", "save_params").put("restart", true)
                .put("params", new JSONObject().put("innodb_buffer_pool_size", "128M")));
        backup = newest(names);
        check("a size with its unit and a restart: in bytes in my.cnf, MySQL restarted once, never SET GLOBAL",
                answered(restarted) && json(restarted).optBoolean("restarted") && restarts.get() == r0 + 1
                && Files.readString(cnf).contains("innodb_buffer_pool_size = 134217728"));
        check("  the copy an unfinished check left eleven minutes ago is gone, one of a moment ago stays, its own is not left",
                checks(cnf.getParent()).equals(List.of(".my.cnf.987.check")));
        Files.delete(inUse);
        check("  its line says the restart (" + last("MYSQL_PARAMS_SAVED") + ")",
                last("MYSQL_PARAMS_SAVED").equals("Admin|innodb_buffer_pool_size=128M backup=" + backup + " restarted=true|" + FakeExchange.IP));
        notStarting.set(1);
        names = backupNames();
        String was = Files.readString(cnf);
        r0 = restarts.get();
        FakeExchange notBack = post(new JSONObject().put("action", "save_params").put("restart", true)
                .put("params", new JSONObject().put("innodb_buffer_pool_size", "256M")));
        backup = newest(names);
        check("  MySQL not starting with them: 500 \"the previous one is back\", my.cnf as it was, MySQL started again with it, its line says so",
                refused(notBack, 500, tr("server.mysqlConf.putBack")) && Files.readString(cnf).equals(was) && restarts.get() == r0 + 2
                && last("MYSQL_PARAMS_SAVED").equals("Admin|innodb_buffer_pool_size=256M backup=" + backup + " restarted=false put back|" + FakeExchange.IP));

        // Every refused request asks for a restart (replaced): if a fault let one through, nothing would reach MySQL with
        // SET GLOBAL, and max_connections is its own value with a space.
        String before = state();
        Object[][] bad = {
            { "max_connections", " " + current, "max_connections" },
            { "max_connections", current + " ", "max_connections" },
            { "max_connections", true, "max_connections" },
            { "innodb_buffer_pool_size", "1.5G", "innodb_buffer_pool_size" },
            { "innodb_buffer_pool_size", "9999999999G", "innodb_buffer_pool_size" },
            { "innodb_buffer_pool_size", "abc", "innodb_buffer_pool_size" },
            { "general_log", "ON", "general_log" },
            { "max_connections = 1, GLOBAL x", "1", "?" },
        };
        for (Object[] b : bad) {
            FakeExchange r = post(new JSONObject().put("action", "save_params").put("restart", true).put("params", new JSONObject().put((String) b[0], b[1])));
            check("\"" + b[0] + "\" = \"" + b[1] + "\": 400, refused and never trimmed or skipped, nothing written",
                    refused(r, 400, tr("server.mysqlConfig.badParam", Map.of("name", b[2]))) && state().equals(before));
        }
        FakeExchange half = post(new JSONObject().put("action", "save_params").put("restart", true)
                .put("params", new JSONObject().put("max_connections", current).put("wait_timeout", "28800; DROP")));
        check("one good value and one bad: the request refused whole, the good one not written either",
                refused(half, 400, tr("server.mysqlConfig.badParam", Map.of("name", "wait_timeout"))) && state().equals(before));
        check("no parameter: 400; parameters that are not an object, or none at all: 400",
                refused(post(new JSONObject().put("action", "save_params").put("restart", true).put("params", new JSONObject())), 400, tr("server.common.missingData"))
                && refused(post(new JSONObject().put("action", "save_params").put("restart", true).put("params", "max_connections=1")), 400, tr("server.common.badRequest"))
                && refused(post(new JSONObject().put("action", "save_params").put("restart", true)), 400, tr("server.common.badRequest")) && state().equals(before));
        check("MySQL's max_connections as it was (" + global("max_connections") + ")", global("max_connections").equals(current));
    }

    static void mycnf() throws Exception {
        OUT.println("\n== my.cnf's text ==");
        String before = state();
        FakeExchange ok = post(new JSONObject().put("action", "validate_mycnf").put("content", "[mysqld]\nport = 3306\n"));
        check("a text checked: valid, nothing written, no line", answered(ok) && json(ok).optBoolean("valid") && state().equals(before));
        check("  without [mysqld], with a line that is not a setting: not valid, the line said",
                json(post(new JSONObject().put("action", "validate_mycnf").put("content", "port = 3306\n"))).optString("message").equals(tr("server.mysqlConf.noMysqld"))
                && json(post(new JSONObject().put("action", "validate_mycnf").put("content", "[mysqld]\nnot a setting\n"))).optString("message")
                        .equals(tr("server.mysqlConf.badSyntax", Map.of("line", 2, "text", "not a setting"))));
        check("  a setting that is a name alone, and a line that includes a folder: valid",
                json(post(new JSONObject().put("action", "validate_mycnf").put("content", "[mysqld]\nskip-name-resolve\n!includedir /usr/local/etc/mysql/conf.d\n"))).optBoolean("valid"));
        check("  a character outside plain ASCII: not valid, its line said",
                json(post(new JSONObject().put("action", "validate_mycnf").put("content", "[mysqld]\nport = 3306 é\n"))).optString("message")
                        .equals(tr("server.mysqlConf.badText", Map.of("line", 2))) && state().equals(before));
        FakeExchange accent = post(new JSONObject().put("action", "save_mycnf").put("content", "[mysqld]\n# café\nport = 3306\n"));
        FakeExchange nul = post(new JSONObject().put("action", "save_mycnf").put("content", "[mysqld]\nport = 3306\u0000\n"));
        check("a text with a character outside plain ASCII, or a NUL: 400, its line said, nothing written",
                refused(accent, 400, tr("server.mysqlConf.badText", Map.of("line", 2))) && refused(nul, 400, tr("server.mysqlConf.badText", Map.of("line", 2)))
                && state().equals(before));
        check("  no text at all: 400", refused(post(new JSONObject().put("action", "save_mycnf")), 400, tr("server.common.badRequest")) && state().equals(before));
        String text = "[mysqld]\r\n\tport = 3306\r\nmax_connections = 151\n";
        List<String> names = backupNames();
        int r0 = restarts.get(), p0 = pf.get();
        FakeExchange saved = post(new JSONObject().put("action", "save_mycnf").put("content", text));
        String backup = newest(names);
        check("a text with tabs and CR LF: written as it is, MySQL restarted, pf following it, a backup of the text before",
                answered(saved) && json(saved).optBoolean("restarted") && Files.readString(cnf).equals(text) && restarts.get() == r0 + 1
                && pf.get() == p0 + 1 && isBackup(backup));
        check("  its line: the size, the backup, the restart (" + last("MYSQL_MYCNF_SAVED") + ")",
                last("MYSQL_MYCNF_SAVED").equals("Admin|bytes=" + text.length() + " backup=" + backup + " restarted=true|" + FakeExchange.IP));
        notStarting.set(1);
        names = backupNames();
        r0 = restarts.get();
        String other = "[mysqld]\nport = 3306\nmax_connections = 152\n";
        FakeExchange notBack = post(new JSONObject().put("action", "save_mycnf").put("content", other));
        backup = newest(names);
        check("  MySQL not starting with a text: 500 \"the previous one is back\", my.cnf as it was, MySQL started again with it, its line says so",
                refused(notBack, 500, tr("server.mysqlConf.putBack")) && Files.readString(cnf).equals(text) && restarts.get() == r0 + 2
                && last("MYSQL_MYCNF_SAVED").equals("Admin|bytes=" + other.length() + " backup=" + backup + " restarted=false put back|" + FakeExchange.IP));
        restartWorks = false;
        FakeExchange down = post(new JSONObject().put("action", "save_mycnf").put("content", other));
        restartWorks = true;
        check("  MySQL down also with the previous one: 500, said, my.cnf as it was, its line says so",
                refused(down, 500, tr("server.mysqlConf.down")) && Files.readString(cnf).equals(text)
                && last("MYSQL_MYCNF_SAVED").endsWith(" restarted=false put back, MySQL down|" + FakeExchange.IP));

        // What MySQL itself refuses (the real mysqld --validate-config, as mysql): nothing written, MySQL never touched.
        String[][] refusedByMysql = {
            { "an option MySQL does not know", "[mysqld]\nport = 3306\nwrong_word = 1\n", "unknown variable 'wrong_word=1'." },
            { "a value that is not one", "[mysqld]\ninnodb_buffer_pool_size = lots\n", "'innodb-buffer-pool-size'" },
            { "a choice that is not one", "[mysqld]\nbinlog_format = NONE\n", "Error while setting value 'NONE' to 'binlog_format'." },
            { "a group not closed", "[mysqld]\nport = 3306\n[mysqld\n", "in config file my.cnf at line 3" },
        };
        for (String[] c : refusedByMysql) {
            r0 = restarts.get();
            FakeExchange r = post(new JSONObject().put("action", "save_mycnf").put("content", c[1]));
            String said = json(r).optString("error");
            check(c[0] + ": 400 with MySQL's words, my.cnf as it was, MySQL not restarted, no file left, its line says so (" + said + ")",
                    r.status == 400 && said.startsWith(tr("server.mysqlConf.refused", Map.of("why", ""))) && said.contains(c[2]) && clean(r)
                    && !said.contains("/usr/") && Files.readString(cnf).equals(text) && restarts.get() == r0
                    && java.util.Arrays.stream(folder.toFile().list()).noneMatch(n -> n.endsWith(".check"))
                    && last("MYSQL_MYCNF_SAVED").endsWith(" restarted=false refused|" + FakeExchange.IP));
        }
        check("badMycnfLine: the first line out of the whitelist, or 0",
                MysqlConfigApi.badMycnfLine("[mysqld]\n\tport = 1\r\n") == 0 && MysqlConfigApi.badMycnfLine("a\nb\nc\u007f") == 3
                && MysqlConfigApi.badMycnfLine(" ") == 1);
    }

    static void remote() throws Exception {
        OUT.println("\n== MySQL from other machines ==");
        String before = state();
        check("a switch that is not true or false (\"yes\", none): 400, nothing written",
                refused(post(new JSONObject().put("action", "set_remote_connections").put("enable", "yes")), 400, tr("server.common.badRequest"))
                && refused(post(new JSONObject().put("action", "set_remote_connections")), 400, tr("server.common.badRequest")) && state().equals(before));
        List<String> names = backupNames();
        int p0 = pf.get();
        FakeExchange on = post(new JSONObject().put("action", "set_remote_connections").put("enable", true));
        String backup = newest(names);
        check("open: bind-address " + org.daemoxcp.web.system.MysqlListen.bindFor(true) + " in my.cnf, MySQL restarted, pf following",
                answered(on) && Files.readString(cnf).contains("bind-address = " + org.daemoxcp.web.system.MysqlListen.bindFor(true)) && pf.get() == p0 + 1);
        check("  its line (" + last("MYSQL_REMOTE_SET") + ")",
                last("MYSQL_REMOTE_SET").equals("Admin|enable=true backup=" + backup + " restarted=true|" + FakeExchange.IP));
        notStarting.set(1);
        names = backupNames();
        String open = Files.readString(cnf);
        FakeExchange off = post(new JSONObject().put("action", "set_remote_connections").put("enable", false));
        backup = newest(names);
        check("closed with MySQL not starting: 500 \"the previous one is back\", my.cnf as it was, its line says so",
                refused(off, 500, tr("server.mysqlConf.putBack")) && Files.readString(cnf).equals(open)
                && last("MYSQL_REMOTE_SET").equals("Admin|enable=false backup=" + backup + " restarted=false put back|" + FakeExchange.IP));
        check("closed: bind-address 127.0.0.1", answered(post(new JSONObject().put("action", "set_remote_connections").put("enable", false)))
                && Files.readString(cnf).contains("bind-address = 127.0.0.1"));
        before = state();
        FakeExchange badClient = post(new JSONObject().put("action", "add_remote_client").put("address", "not an address").put("label", "x"));
        check("an address of the list that is not one: 400, the reason in the panel's language, no line",
                badClient.status == 400 && !json(badClient).optBoolean("success", true) && json(badClient).length() == 2
                && !json(badClient).optString("error").isEmpty() && audit("MYSQL_CLIENT_ADDED").isEmpty() && state().equals(before));
    }

    static JSONObject access(String mode) {
        return new JSONObject().put("action", "set_remote_access").put("mode", mode);
    }

    static void remoteAccess() throws Exception {
        OUT.println("\n== Who reaches MySQL from outside: this machine, the list, everyone ==");
        events.clear();
        String bad = tr("server.common.badRequest"), before = state();
        check("a choice that is not one of the three (\"all\", true, none): 400, nothing written, nothing set",
                refused(post(access("all")), 400, bad) && refused(post(new JSONObject().put("action", "set_remote_access").put("mode", true)), 400, bad)
                && refused(post(new JSONObject().put("action", "set_remote_access")), 400, bad) && state().equals(before) && events.isEmpty());
        List<String> names = backupNames();
        int p0 = pf.get();
        FakeExchange ev = post(access("everyone"));
        String backup = newest(names);
        check("everyone, from this machine: my.cnf opened and MySQL restarted first, everyone after, pf following (" + events + ")",
                answered(ev) && Files.readString(cnf).contains("bind-address = " + org.daemoxcp.web.system.MysqlListen.bindFor(true))
                && events.equals(List.of("restart", "everyone=true")) && pf.get() == p0 + 1);
        check("  its line (" + last("MYSQL_REMOTE_ACCESS_SET") + ")",
                last("MYSQL_REMOTE_ACCESS_SET").equals("Admin|mode=everyone before=local backup=" + backup + " restarted=true|" + FakeExchange.IP));
        check("  the answer: everyone, and what protects MySQL from outside (the TLS page's choices), nothing of the server's",
                json(ev).optBoolean("everyone") && json(ev).optBoolean("tlsRequired") && json(ev).optBoolean("clientCertRequired") && clean(ev));

        events.clear();
        names = backupNames();
        String cnfBefore = hash(cnf);
        FakeExchange list = post(access("list"));
        check("the list, from everyone: everyone no more, my.cnf as it was, MySQL not restarted, pf following (" + events + ")",
                answered(list) && events.equals(List.of("everyone=false")) && hash(cnf).equals(cnfBefore) && backupNames().equals(names)
                && pf.get() == p0 + 2 && last("MYSQL_REMOTE_ACCESS_SET").equals("Admin|mode=list before=everyone backup=- restarted=unneeded|" + FakeExchange.IP));

        post(access("everyone"));
        events.clear();
        names = backupNames();
        FakeExchange local = post(access("local"));
        backup = newest(names);
        check("this machine, from everyone: everyone no more BEFORE MySQL listens otherwise (" + events + "), bind-address 127.0.0.1",
                answered(local) && events.equals(List.of("everyone=false", "restart")) && Files.readString(cnf).contains("bind-address = 127.0.0.1")
                && last("MYSQL_REMOTE_ACCESS_SET").equals("Admin|mode=local before=everyone backup=" + backup + " restarted=true|" + FakeExchange.IP));

        events.clear();
        names = backupNames();
        cnfBefore = hash(cnf);
        int r0 = restarts.get();
        check("the same choice again: my.cnf as it was, no copy, MySQL not restarted (" + events + ")",
                answered(post(access("local"))) && events.isEmpty() && hash(cnf).equals(cnfBefore) && backupNames().equals(names) && restarts.get() == r0);

        for (String mode : new String[] { "list", "everyone" }) {
            notStarting.set(1);
            names = backupNames();
            events.clear();
            FakeExchange notBack = post(access(mode));
            backup = newest(names);
            check(mode + ", MySQL not starting: 500 \"the previous one is back\", MySQL for this machine only, never everyone, its line says so (" + events + ")",
                    refused(notBack, 500, tr("server.mysqlConf.putBack")) && events.equals(List.of("restart", "restart")) && !everyone
                    && Files.readString(cnf).contains("bind-address = 127.0.0.1")
                    && last("MYSQL_REMOTE_ACCESS_SET").equals("Admin|mode=" + mode + " before=local backup=" + backup + " restarted=false put back|" + FakeExchange.IP));
        }
        check("the list, MySQL starting: open to the list", answered(post(access("list"))));

        everyoneSaves = false;
        events.clear();
        FakeExchange notSaved = post(access("everyone"));
        everyoneSaves = true;
        check("everyone not saved: 500 with the list's reason, said in its line, still not everyone",
                refused(notSaved, 500, tr("mysqlConf.clients.err.notSaved")) && !everyone
                && last("MYSQL_REMOTE_ACCESS_SET").equals("Admin|mode=everyone before=list backup=- restarted=unneeded everyone=not saved|" + FakeExchange.IP));

        everyone = true;
        events.clear();
        post(new JSONObject().put("action", "set_remote_connections").put("enable", false));
        check("the old switch closed: everyone goes with it, so opening again means the list (" + events + ")",
                events.contains("everyone=false") && !everyone);
        events.clear();
    }

    static void kafka() throws Exception {
        OUT.println("\n== Kafka's parameters ==");
        List<String> names = backupNames();
        FakeExchange fixed = post(new JSONObject().put("action", "fix_kafka").put("params", new JSONArray().put("binlog_format").put("sync_binlog")));
        String backup = newest(names);
        check("two of Kafka's parameters at the values Kafka needs, MySQL restarted",
                answered(fixed) && Files.readString(cnf).contains("binlog_format = ROW") && Files.readString(cnf).contains("sync_binlog = 1"));
        check("  its line (" + last("MYSQL_KAFKA_FIXED") + ")",
                last("MYSQL_KAFKA_FIXED").equals("Admin|params=binlog_format,sync_binlog backup=" + backup + " restarted=true|" + FakeExchange.IP));
        String before = state();
        check("a parameter that is not Kafka's, one that is not a name, none, a list that is not one: 400, nothing written",
                refused(post(new JSONObject().put("action", "fix_kafka").put("params", new JSONArray().put("general_log"))), 400,
                        tr("server.mysqlConfig.badParam", Map.of("name", "general_log")))
                && refused(post(new JSONObject().put("action", "fix_kafka").put("params", new JSONArray().put(1))), 400,
                        tr("server.mysqlConfig.badParam", Map.of("name", "?")))
                && refused(post(new JSONObject().put("action", "fix_kafka").put("params", new JSONArray())), 400, tr("server.common.missingData"))
                && refused(post(new JSONObject().put("action", "fix_kafka").put("params", "binlog_format")), 400, tr("server.common.badRequest"))
                && state().equals(before));
        notStarting.set(1);
        String was = Files.readString(cnf);
        FakeExchange notBack = post(new JSONObject().put("action", "fix_kafka").put("params", new JSONArray().put("binlog_row_image")));
        check("  MySQL not starting: 500 \"the previous one is back\", my.cnf as it was, its line says so",
                refused(notBack, 500, tr("server.mysqlConf.putBack")) && Files.readString(cnf).equals(was)
                && last("MYSQL_KAFKA_FIXED").endsWith(" restarted=false put back|" + FakeExchange.IP));
    }

    static void kill() throws Exception {
        OUT.println("\n== Processes killed ==");
        Connection victim = root();
        long id;
        try (Statement st = victim.createStatement(); ResultSet r = st.executeQuery("SELECT CONNECTION_ID()")) {
            r.next();
            id = r.getLong(1);
        }
        FakeExchange killed = post(new JSONObject().put("action", "kill_processes").put("ids", new JSONArray().put(id)));
        boolean dead;
        try (Statement st = victim.createStatement()) {
            st.executeQuery("SELECT 1");
            dead = false;
        } catch (java.sql.SQLException e) {
            dead = true;
        }
        try { victim.close(); } catch (Exception ignored) { }
        check("this test's own connection killed (" + id + "): it no longer answers", answered(killed) && json(killed).optInt("killed") == 1 && dead);
        check("  its line: how many of how many, which (" + last("MYSQL_PROCESSES_KILLED") + ")",
                last("MYSQL_PROCESSES_KILLED").equals("Admin|killed=1 of=1 ids=" + id + "|" + FakeExchange.IP));
        FakeExchange gone = post(new JSONObject().put("action", "kill_processes").put("ids", new JSONArray().put(id)));
        check("  the same id again: nothing killed, said in its line",
                answered(gone) && json(gone).optInt("killed") == 0 && last("MYSQL_PROCESSES_KILLED").equals("Admin|killed=0 of=1 ids=" + id + "|" + FakeExchange.IP));
        // Ids that no process of MySQL's has: a fault that let a request through kills nothing.
        String before = state();
        JSONArray many = new JSONArray();
        for (int i = 0; i < 1001; i++) many.put(900000000000L + i);
        check("an id that is not a number (\"1;DROP\", 1.5), none, a list that is not one, more than 1000: 400, nothing killed, no line",
                refused(post(new JSONObject().put("action", "kill_processes").put("ids", new JSONArray().put(900000000000L).put("1;DROP"))), 400, tr("server.common.badRequest"))
                && refused(post(new JSONObject().put("action", "kill_processes").put("ids", new JSONArray().put(900000000000.5))), 400, tr("server.common.badRequest"))
                && refused(post(new JSONObject().put("action", "kill_processes").put("ids", new JSONArray())), 400, tr("server.common.missingData"))
                && refused(post(new JSONObject().put("action", "kill_processes").put("ids", "900000000000")), 400, tr("server.common.badRequest"))
                && refused(post(new JSONObject().put("action", "kill_processes").put("ids", many)), 400, tr("server.common.badRequest"))
                && state().equals(before));
        List<Long> long200 = new ArrayList<>();
        for (int i = 0; i < 200; i++) long200.add(100000000000000000L + i);
        String said = MysqlConfigApi.idsSaid(long200);
        check("idsSaid: a long list cut under the audit line's 500 characters (" + said.length() + "), a short one whole",
                said.length() <= 404 && said.endsWith(",...") && MysqlConfigApi.idsSaid(List.of(1L, 22L)).equals("1,22"));
    }

    static void slowLog() throws Exception {
        OUT.println("\n== The slow log (a file of mysql's, read and emptied as mysql) ==");
        // The page reads and empties it as mysql (RunAs): a folder mysql can cross, a file of mysql's.
        Path slowFolder = Files.createDirectory(folder.resolve("slow"));
        Files.setPosixFilePermissions(slowFolder, PosixFilePermissions.fromString("rwx--x--x"));
        Path slow = slowFolder.resolve("slow.log");
        Files.writeString(slow, "# Query_time: 3.1  slow query\n");
        Files.setOwner(slow, slow.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName("mysql"));
        String was = MysqlConfigApi.slowLogPath;
        MysqlConfigApi.slowLogPath = slow.toString();
        try {
            check("read as mysql", json(get("?action=slow_log&lines=10")).optString("content").contains("slow query"));
            int lines = audit("MYSQL_SLOW_LOG_CLEARED").size();
            FakeExchange cleared = post(new JSONObject().put("action", "clear_slow_log"));
            check("emptied, its line (" + last("MYSQL_SLOW_LOG_CLEARED") + ")", answered(cleared) && Files.size(slow) == 0
                    && audit("MYSQL_SLOW_LOG_CLEARED").size() == lines + 1 && last("MYSQL_SLOW_LOG_CLEARED").equals("Admin||" + FakeExchange.IP));
            Files.delete(slow);
            FakeExchange none = post(new JSONObject().put("action", "clear_slow_log"));
            check("  no slow log: nothing to empty, said, no line", answered(none) && audit("MYSQL_SLOW_LOG_CLEARED").size() == lines + 1
                    && json(none).optString("message").equals(tr("server.mysqlConf.noLogFile")));
        } finally {
            MysqlConfigApi.slowLogPath = was;
        }
    }

    static void backupNamesMade() throws Exception {
        OUT.println("\n== my.cnf's backups' names ==");
        List<String> made = new ArrayList<>();
        for (int i = 0; i < 3; i++) made.add(MysqlConfigApi.createBackup());
        boolean same = true;
        for (String m : made) same &= java.util.Arrays.equals(Files.readAllBytes(backups.resolve(m)), Files.readAllBytes(cnf));
        check("three backups at once: three names (" + made + "), each my.cnf's bytes; never one over another (the second failed)",
                new java.util.HashSet<>(made).size() == 3 && made.stream().allMatch(MysqlConfigApiTest::isBackup) && same);
        java.time.LocalDateTime when = java.time.LocalDateTime.parse(made.get(0).substring(7, 22), java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"));
        long off = Math.abs(java.time.Duration.between(when, java.time.LocalDateTime.now(java.time.ZoneOffset.UTC)).getSeconds());
        check("  the time in their names is UTC (" + off + " s from now in UTC; the VM's clock is Europe/Rome)", off < 120);
    }

    static void restartReload() throws Exception {
        OUT.println("\n== Restart and reload ==");
        int r0 = restarts.get(), l0 = reloads.get();
        FakeExchange restarted = post(new JSONObject().put("action", "restart"));
        check("restart: MySQL restarted once, its line (" + last("MYSQL_RESTARTED") + ")", answered(restarted) && restarts.get() == r0 + 1
                && last("MYSQL_RESTARTED").equals("Admin|success=true|" + FakeExchange.IP));
        restartWorks = false;
        FakeExchange notBack = post(new JSONObject().put("action", "restart"));
        restartWorks = true;
        check("  not back: 500 \"did not restart\", its line says so", refused(notBack, 500, tr("server.mysqlConf.restartFailed"))
                && last("MYSQL_RESTARTED").equals("Admin|success=false|" + FakeExchange.IP));
        FakeExchange reloaded = post(new JSONObject().put("action", "reload"));
        reloadWorks = false;
        FakeExchange notReloaded = post(new JSONObject().put("action", "reload"));
        reloadWorks = true;
        check("reload: its line; refused by MySQL: 500 \"did not reload\" (it had no text), its line says so",
                answered(reloaded) && reloads.get() == l0 + 2 && refused(notReloaded, 500, tr("server.mysqlConf.reloadFailed"))
                && audit("MYSQL_RELOADED").equals(List.of("Admin|success=true|" + FakeExchange.IP, "Admin|success=false|" + FakeExchange.IP)));
    }

    static void restore() throws Exception {
        OUT.println("\n== A backup restored ==");
        JSONArray list = json(get("?action=backups")).getJSONArray("backups");
        List<String> listed = new ArrayList<>();
        for (int i = 0; i < list.length(); i++) listed.add(list.getJSONObject(i).getString("filename"));
        // The page shows the newest twenty: the one restored is the last of them, not the first of the folder, which this
        // test's many changes may have pushed out.
        check("the backups listed by their names, at most twenty (" + listed.size() + " of " + backupNames().size() + ")",
                listed.size() > 1 && listed.size() == Math.min(20, backupNames().size()) && backupNames().containsAll(listed));
        String oldest = listed.getLast();
        byte[] wanted = Files.readAllBytes(backups.resolve(oldest));
        List<String> names = backupNames();
        FakeExchange restored = post(new JSONObject().put("action", "restore_backup").put("filename", oldest));
        String backup = newest(names);
        check("the oldest restored: my.cnf its bytes, the text before kept, MySQL restarted",
                answered(restored) && java.util.Arrays.equals(Files.readAllBytes(cnf), wanted) && isBackup(backup));
        check("  its line: from which, the backup of the text before (" + last("MYSQL_MYCNF_RESTORED") + ")",
                last("MYSQL_MYCNF_RESTORED").equals("Admin|from=" + oldest + " backup=" + backup + " restarted=true|" + FakeExchange.IP));
        Files.createSymbolicLink(backups.resolve("link.bak"), cnf);
        String before = state();
        check("a name with a folder, one that is not there, a link: 404 \"not found\", nothing written; no name: 400",
                refused(post(new JSONObject().put("action", "restore_backup").put("filename", "../my.cnf")), 404, tr("server.mysqlConf.noBackup"))
                && refused(post(new JSONObject().put("action", "restore_backup").put("filename", "nope.bak")), 404, tr("server.mysqlConf.noBackup"))
                && refused(post(new JSONObject().put("action", "restore_backup").put("filename", "link.bak")), 404, tr("server.mysqlConf.noBackup"))
                && refused(post(new JSONObject().put("action", "restore_backup")), 400, tr("server.common.badRequest")) && state().equals(before));
        Files.delete(backups.resolve("link.bak"));
        Files.writeString(cnf, "[mysqld]\nport = 3306\nmax_connections = 153\n");
        String was = Files.readString(cnf);
        notStarting.set(1);
        FakeExchange notBack = post(new JSONObject().put("action", "restore_backup").put("filename", oldest));
        check("  MySQL not starting with it: 500 \"the previous one is back\", my.cnf as it was, its line says so",
                refused(notBack, 500, tr("server.mysqlConf.putBack")) && Files.readString(cnf).equals(was)
                && last("MYSQL_MYCNF_RESTORED").endsWith(" restarted=false put back|" + FakeExchange.IP));
        Files.writeString(backups.resolve("wrong.bak"), "[mysqld]\nwrong_word = 1\n");
        FakeExchange wrong = post(new JSONObject().put("action", "restore_backup").put("filename", "wrong.bak"));
        check("  a backup MySQL refuses: 400 with its words, my.cnf as it was", wrong.status == 400
                && json(wrong).optString("error").contains("unknown variable 'wrong_word=1'.") && Files.readString(cnf).equals(was));
        Files.delete(backups.resolve("wrong.bak"));
        Files.setPosixFilePermissions(cnf, PosixFilePermissions.fromString("rw-------"));
        check("  one root's alone (as a restore left it until 05/12/2026) made readable by mysqld before the restart",
                answered(post(new JSONObject().put("action", "restore_backup").put("filename", oldest)))
                && PosixFilePermissions.toString(Files.getPosixFilePermissions(cnf)).equals("rw-r--r--"));
    }

    static void failures(Path secrets) throws Exception {
        OUT.println("\n== Failures, said by their kind ==");
        Path aside = folder.resolve("my.cnf.aside");
        Files.move(cnf, aside);
        Files.createDirectory(cnf);
        String before = state();
        FakeExchange read = get("?action=get_mycnf");
        FakeExchange save = post(new JSONObject().put("action", "save_params").put("params", new JSONObject().put("max_connections", global("max_connections"))));
        check("my.cnf that cannot be read (a folder): 500, \"IOException\", never the exception's words or the path ("
                + json(read).optString("error") + ")", refused(read, 500, tr("server.common.failedKind", Map.of("kind", "IOException")))
                && refused(save, 500, tr("server.common.failedKind", Map.of("kind", "IOException"))) && clean(read) && clean(save)
                && state().equals(before));
        Files.delete(cnf);
        Files.move(aside, cnf);

        Properties p = new Properties();
        try (var in = Files.newInputStream(secrets)) { p.load(in); }
        String real = p.getProperty(org.daemoxcp.web.security.PanelSecrets.MYSQL_ROOT_PASSWORD);
        byte[] original = Files.readAllBytes(secrets);
        p.setProperty(org.daemoxcp.web.security.PanelSecrets.MYSQL_ROOT_PASSWORD, "wrong-" + real);
        try (var out = Files.newOutputStream(secrets)) { p.store(out, null); }
        try {
            before = state();
            FakeExchange params = get("?action=get_params");
            FakeExchange kill = post(new JSONObject().put("action", "kill_processes").put("ids", new JSONArray().put(900000000000L)));
            String said = tr("server.common.failedKind", Map.of("kind", "MySQL error 1045, SQLSTATE 28000"));
            check("MySQL refusing root: 500, its error number and SQLSTATE, never its words (" + json(params).optString("error") + ")",
                    refused(params, 500, said) && refused(kill, 500, said) && clean(params) && clean(kill) && state().equals(before));
        } finally {
            Files.write(secrets, original);
        }
        check("  the password back: MySQL answers again", json(get("?action=get_params")).optBoolean("success"));

        // MysqlLocal.said, which every MySQL page uses: the number and a SQLSTATE of five letters or digits, nothing else.
        String path = "Access denied for user 'x'@'localhost' (/var/db/mysql/mysql.sock)";
        check("  said: number and SQLSTATE, never the words", "MySQL error 1045, SQLSTATE 28000".equals(
                org.daemoxcp.web.db.MysqlLocal.said(new java.sql.SQLException(path, "28000", 1045))));
        check("  a SQLSTATE that is not five letters or digits is never said (it is the driver's text): the number alone",
                "MySQL error 1045".equals(org.daemoxcp.web.db.MysqlLocal.said(new java.sql.SQLException(path, "<b>/var/db", 1045)))
                && "MySQL error 1045".equals(org.daemoxcp.web.db.MysqlLocal.said(new java.sql.SQLException(path, "2800", 1045)))
                && "MySQL error 1045".equals(org.daemoxcp.web.db.MysqlLocal.said(new java.sql.SQLException(path, "28000\n", 1045)))
                && "MySQL error 1045".equals(org.daemoxcp.web.db.MysqlLocal.said(new java.sql.SQLException(path, "hy000", 1045))));
        check("  no number: the SQLSTATE alone; neither: the kind; another exception: its kind, never its words",
                "SQLSTATE HY000".equals(org.daemoxcp.web.db.MysqlLocal.said(new java.sql.SQLException(path, "HY000", 0)))
                && "SQLException".equals(org.daemoxcp.web.db.MysqlLocal.said(new java.sql.SQLException(path, null, 0)))
                && "SQLException".equals(org.daemoxcp.web.db.MysqlLocal.said(new java.sql.SQLException(path, "/var", 0)))
                && "IOException".equals(org.daemoxcp.web.db.MysqlLocal.said(new java.io.IOException(path))));
    }

    static void sources() throws Exception {
        OUT.println("\n== The sources ==");
        String api = Files.readString(Path.of("src/main/java/org/daemoxcp/web/handlers/mysql/MysqlConfigApi.java"));
        check("the page's frame is the pages' (ExchangeHelpers.serve), no answer of its own, no token in the body",
                api.contains("ExchangeHelpers.serve(exchange, LOGGER,") && !api.contains("sendJsonResponse") && !api.contains("csrf_token")
                && !api.contains("getCsrfToken"));
        int save = api.indexOf("private void saveQuickParams("), size = api.indexOf("private String parseSize(");
        check("  no exception's words to a page, no value trimmed (r4)", !api.contains("getMessage()")
                && !api.substring(save, api.indexOf("\n    }\n", save)).contains(".trim()")
                && !api.substring(size, api.indexOf("\n    }\n", size)).contains(".trim()"));
        String js = Files.readString(Path.of("src/main/resources/assets/pages/mysql-config.js"));
        check("the page's script: the token in the X-CSRF-Token header, never in the body, never taken from an answer",
                js.contains("opts.headers['X-CSRF-Token'] = csrfToken") && !js.contains("body.csrf_token") && !js.contains("data.csrf_token"));
    }

    static void workPart() throws Exception {
        OUT.println("\n== In the work part ==");
        org.daemoxcp.web.util.Shell.workPartOnly();
        String before = state();
        FakeExchange restart = post(new JSONObject().put("action", "restart"));
        FakeExchange clients = get("?action=remote_clients");
        check("an action of root's (restart, the list of addresses): 404, nothing done",
                refused(restart, 404, tr("server.access.forbidden")) && refused(clients, 404, tr("server.access.forbidden")) && state().equals(before));
        check("  its own: served (info, a text checked)", answered(get("?action=info"))
                && json(post(new JSONObject().put("action", "validate_mycnf").put("content", "[mysqld]\n"))).optBoolean("valid"));
    }

    static void deleteTree(Path p) throws Exception {
        if (!Files.exists(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return;
        try (var w = Files.walk(p)) { w.sorted(java.util.Comparator.reverseOrder()).forEach(x -> x.toFile().delete()); }
    }
}
