package org.daemoxcp.web.handlers.mysql;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

// ============== MYSQL CONFIG API ==============
public class MysqlConfigApi implements HttpHandler {
    private static final Logger LOGGER = Logger.getLogger(MysqlConfigApi.class.getName());
    /** my.cnf and its backups' folder; a test gives its own (MysqlConfigApiTest), never MySQL's. */
    static volatile String myCnfPath = "/usr/local/etc/mysql/my.cnf";
    static volatile String backupFolder = "/usr/local/etc/mysql/backups";
    /**
     * MySQL restarted and reloaded by its rc.d script, true when it answered 0, and pf following my.cnf (PfPolicy); a
     * test gives its own, so that MySQL, which other tests use at the same time, is never restarted by this one.
     */
    static volatile java.util.function.BooleanSupplier restarter = () -> mysqlService("restart");
    static volatile java.util.function.BooleanSupplier reloader = () -> mysqlService("reload");
    static volatile Runnable pfFollows = org.daemoxcp.web.security.PfPolicy::ensure;
    /** The choice "everyone" of the list (MysqlClients), read and set; others in the tests, which never touch the real list or pf. */
    static volatile java.util.function.BooleanSupplier everyoneNow = org.daemoxcp.web.system.MysqlClients::everyone;
    static volatile java.util.function.Function<Boolean, JSONObject> everyoneSet = org.daemoxcp.web.system.MysqlClients::setEveryone;
    /** The MySQL TLS page's choices (encryption required, client certificate required), or null when not known. */
    static volatile java.util.function.Supplier<JSONObject> tlsChoices = () ->
            org.daemoxcp.web.Main.dbManager == null ? null : org.daemoxcp.web.Main.dbManager.getMysqlSslConfigDb();
    /** Who reaches MySQL from outside, by name: this machine only, the list, everyone. */
    static final java.util.List<String> REMOTE_MODES = java.util.List.of("local", "list", "everyone");

    /**
     * my.cnf written with the text. One that was there keeps its rights; a new one is root's and readable by mysqld
     * (rw-r--r--, MysqlTlsConf.RIGHTS), whatever the panel's umask (077): mysqld reads its option files as mysql, and
     * one it cannot read is skipped. Until 05/12/2026 a new one was the panel's alone.
     */
    public static void writeMyCnf(Path file, String content) throws IOException {
        writeMyCnf(file, content.getBytes(StandardCharsets.UTF_8));
    }

    /** writeMyCnf with the bytes as they are (a backup's). */
    static void writeMyCnf(Path file, byte[] content) throws IOException {
        // Whole, or as it was: with the disk full an empty my.cnf would stop MySQL. A link stays, what it leads to is written.
        Path real = Files.isSymbolicLink(file) && Files.exists(file) ? file.toRealPath() : file;
        org.daemoxcp.web.system.AtomicReplace.bytesKeepingRights(real, content, org.daemoxcp.web.system.MysqlTlsConf.RIGHTS);
    }

    /**
     * my.cnf given a backup's bytes (writeMyCnf: one that was there keeps its rights), then made readable by
     * mysqld if it was not (MysqlTlsConf.readable). What that did, or null. Until 05/12/2026 the restore was a Files.copy
     * with REPLACE_EXISTING: a new my.cnf with the backup's rights less the panel's umask, root's alone (the backups are
     * made under the 077 too), which mysqld, reading its option files as mysql, could not read at its restart.
     */
    public static String restoreMyCnf(Path backup, Path myCnf) throws IOException {
        writeMyCnf(myCnf, Files.readAllBytes(backup));
        return org.daemoxcp.web.system.MysqlTlsConf.readable(myCnf);
    }
    /** MySQL's slow log; a test gives a file of its own, mysql's, never MySQL's. */
    static volatile String slowLogPath = "/var/db/mysql/slow.log";

    // Kafka required values
    private static final Map<String, String> KAFKA_REQUIRED = new LinkedHashMap<>();
    static {
        KAFKA_REQUIRED.put("binlog_format", "ROW");
        KAFKA_REQUIRED.put("binlog_row_image", "FULL");
        KAFKA_REQUIRED.put("log_bin", "ON");
        KAFKA_REQUIRED.put("server_id", "1"); // Any value > 0
        KAFKA_REQUIRED.put("sync_binlog", "1"); // Critical for Debezium consistency
    }

    /** The longest body: my.cnf's text, which the page sends whole. Beyond it 413, never read further. */
    static final int MAX_BODY = 256 * 1024;

    /**
     * GET ?action=... reads, POST {action, ...} with the session's CSRF token in the X-CSRF-Token header changes; the
     * work part serves only its own actions (WorkPart.MYSQL_CONFIG_ACTIONS).
     *
     * <p>In the pages' shape since PAGES-SHAPE.md: until 06/12/2026 another method got an English 405 without Allow, the
     * body was read whole whatever its size, the token came in the body and went back in every answer, a failure put
     * the exception's words into the page (a path among them, rule r19) with a 200, a query parameter was never decoded
     * and a "lines" that was not a number answered 500, a parameter's value with spaces at its ends was trimmed (rule
     * r4: refused), and of the changes only the list of addresses wrote a line in the audit log (rule r22).
     */
    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            if ("GET".equals(exchange.getRequestMethod())) {
                handleGetRequest(exchange);
                return;
            }
            if (!ExchangeHelpers.csrf(exchange, sessionId)) return;
            JSONObject request = ExchangeHelpers.request(exchange, MAX_BODY);
            if (request == null) return;
            handlePostRequest(exchange, sessionId, request);
        }, "GET", "POST");
    }

    /** An action's refusal: the status and the text, sent by {@link #answer} as {"success": false, "error": text}. */
    private static void refuse(JSONObject response, int status, String text) {
        response.put("success", false).put("error", text).put(STATUS, status);
    }

    /** What failed, for the page: MySQL's error number and SQLSTATE or the exception's kind, never its words (r19). */
    private static void failed(JSONObject response, Exception e) {
        refuse(response, 500, I18n.tr("server.common.failedKind", Map.of("kind", org.daemoxcp.web.db.MysqlLocal.said(e))));
    }

    /** The key under which an action says its status to {@link #answer}; never sent. */
    private static final String STATUS = "\u0000status";

    /**
     * An action's answer: 200, or its refusal (refuse) with its status and nothing else of what it had put. A failure
     * put another way has no status: it throws, and serve answers 500 "Internal error".
     */
    private static void answer(HttpExchange exchange, JSONObject response) throws IOException {
        if (response.optBoolean("success", true)) ExchangeHelpers.json(exchange, 200, response);
        else ExchangeHelpers.failText(exchange, response.getInt(STATUS), response.getString("error"));
    }

    private void handleGetRequest(HttpExchange exchange) throws IOException {
        String rawQuery = exchange.getRequestURI().getRawQuery();
        // The same reading of the action as the root part's, which forwards the work part's actions (WorkPart).
        String action = org.daemoxcp.web.system.WorkPart.queryAction(rawQuery);
        if (action == null) {
            ExchangeHelpers.fail(exchange, 400, "server.common.unknownRequest");
            return;
        }
        if (refusedHere(exchange, action)) return;

        JSONObject response = new JSONObject();
        switch (action) {
            case "info":
                getMysqlInfo(response);
                break;
            case "kafka_check":
                checkKafkaParams(response);
                break;
            case "get_params":
                getQuickParams(response);
                break;
            case "get_mycnf":
                getMycnfContent(response);
                break;
            case "variables":
                getVariables(response);
                break;
            case "status":
                getStatus(response);
                break;
            case "processlist":
                getProcessList(response);
                break;
            case "slow_log":
                // A number of lines, digits only; without it 100 (r4: anything else refused, never read as a number).
                String lines = ExchangeHelpers.param(rawQuery, "lines");
                if (lines != null && !lines.matches("[0-9]{1,5}")) {
                    ExchangeHelpers.fail(exchange, 400, "server.common.badRequest");
                    return;
                }
                getSlowLog(response, lines == null ? 100 : Integer.parseInt(lines));
                break;
            case "security_check":
                runSecurityCheck(response);
                break;
            case "backups":
                listBackups(response);
                break;
            case "remote_clients":
                getRemoteClients(response);
                break;
            default:
                refuse(response, 400, I18n.tr("server.common.unknownAction", Map.of("action", action)));
        }
        answer(exchange, response);
    }

    private void handlePostRequest(HttpExchange exchange, String sessionId, JSONObject request) throws IOException {
        String action = request.optString("action", "");
        if (refusedHere(exchange, action)) return;
        JSONObject response = new JSONObject();
        try {
            switch (action) {
                case "restart": {
                    boolean done = restartMysql();
                    if (done) response.put("success", true);
                    else refuse(response, 500, I18n.tr("server.mysqlConf.restartFailed"));
                    ExchangeHelpers.audit(exchange, sessionId, "MYSQL_RESTARTED", "success=" + done);
                    break;
                }
                case "reload": {
                    boolean done = reloadMysql();
                    if (done) response.put("success", true);
                    else refuse(response, 500, I18n.tr("server.mysqlConf.reloadFailed"));
                    ExchangeHelpers.audit(exchange, sessionId, "MYSQL_RELOADED", "success=" + done);
                    break;
                }
                case "save_params":
                    saveQuickParams(exchange, sessionId, request, response);
                    break;
                case "save_mycnf":
                    saveMycnf(exchange, sessionId, request, response);
                    break;
                case "set_remote_connections":
                    setRemoteConnections(exchange, sessionId, request, response);
                    break;
                case "set_remote_access":
                    setRemoteAccess(exchange, sessionId, request, response);
                    break;
                case "add_remote_client":
                    changeRemoteClients(exchange, sessionId, request, response, true);
                    break;
                case "remove_remote_client":
                    changeRemoteClients(exchange, sessionId, request, response, false);
                    break;
                case "fix_kafka":
                    fixKafkaParams(exchange, sessionId, request, response);
                    break;
                case "kill_processes":
                    killProcesses(exchange, sessionId, request, response);
                    break;
                case "clear_slow_log":
                    clearSlowLog(exchange, sessionId, response);
                    break;
                case "restore_backup":
                    restoreBackup(exchange, sessionId, request, response);
                    break;
                case "validate_mycnf":
                    validateMycnf(request, response);
                    break;
                default:
                    refuse(response, 400, I18n.tr("server.common.unknownAction",
                            Map.of("action", action.matches("[a-z_]{1,40}") ? action : "?")));
            }
        } catch (org.json.JSONException missing) {
            // A field missing or of another type: the request is refused as it is, nothing changed (r4).
            response = new JSONObject();
            refuse(response, 400, I18n.tr("server.common.badRequest"));
        }
        answer(exchange, response);
    }

    /** The work part serves only its own actions (WorkPart.MYSQL_CONFIG_ACTIONS): the root part forwards no other. */
    private boolean refusedHere(HttpExchange exchange, String action) throws IOException {
        if (!org.daemoxcp.web.util.Shell.inWorkPart() || org.daemoxcp.web.system.WorkPart.MYSQL_CONFIG_ACTIONS.contains(action)) return false;
        ExchangeHelpers.fail(exchange, 404, "server.access.forbidden");
        return true;
    }

    // ===== GET ACTIONS =====

    private void getMysqlInfo(JSONObject response) {
        response.put("success", true);
        try {
            // MySQL answers on its port (ROOT-REDUCTION.md stage 3: the work part runs no service command; the panel
            // reaches MySQL at 127.0.0.1:3306, as below).
            boolean running = answersOnItsPort();
            response.put("running", running);

            if (running) {
                // Get MySQL version and status via query
                try (Connection conn = getMysqlConnection();
                     Statement stmt = conn.createStatement()) {

                    ResultSet rs = stmt.executeQuery("SELECT VERSION() as version");
                    if (rs.next()) response.put("version", rs.getString("version"));

                    rs = stmt.executeQuery("SHOW GLOBAL STATUS LIKE 'Uptime'");
                    if (rs.next()) {
                        long uptime = rs.getLong("Value");
                        response.put("uptime", formatUptime(uptime));
                    }

                    rs = stmt.executeQuery("SHOW GLOBAL STATUS LIKE 'Threads_connected'");
                    if (rs.next()) response.put("connections", rs.getString("Value"));

                    rs = stmt.executeQuery("SHOW GLOBAL VARIABLES LIKE 'max_connections'");
                    if (rs.next()) response.put("max_connections", rs.getString("Value"));

                    rs = stmt.executeQuery("SHOW GLOBAL VARIABLES LIKE 'bind_address'");
                    if (rs.next()) response.put("bind_address", rs.getString("Value"));
                }
            }
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Error getting MySQL info", e);
            response.put("running", false);
        }
    }

    private void checkKafkaParams(JSONObject response) {
        response.put("success", true);
        JSONObject params = new JSONObject();

        try (Connection conn = getMysqlConnection();
             Statement stmt = conn.createStatement()) {

            for (Map.Entry<String, String> entry : KAFKA_REQUIRED.entrySet()) {
                String varName = entry.getKey();
                String required = entry.getValue();
                JSONObject paramStatus = new JSONObject();

                ResultSet rs = stmt.executeQuery("SHOW GLOBAL VARIABLES LIKE '" + varName + "'");
                if (rs.next()) {
                    String value = rs.getString("Value");
                    paramStatus.put("value", value);

                    if (varName.equals("server_id")) {
                        // server_id must be > 0
                        int id = Integer.parseInt(value);
                        paramStatus.put("ok", id > 0);
                    } else if (varName.equals("log_bin")) {
                        // log_bin can be ON, 1, or a path
                        paramStatus.put("ok", !value.equalsIgnoreCase("OFF") && !value.equals("0"));
                    } else {
                        paramStatus.put("ok", value.equalsIgnoreCase(required));
                    }
                } else {
                    paramStatus.put("value", "N/A");
                    paramStatus.put("ok", false);
                }
                params.put(varName, paramStatus);
            }
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Error checking Kafka params", e);
            failed(response, e);
        }

        response.put("params", params);
    }

    /** The quick parameters: the only ones the page can change with SET GLOBAL and in my.cnf. */
    private static final String[] QUICK_PARAMS = {
        "innodb_buffer_pool_size", "innodb_log_file_size", "innodb_log_buffer_size",
        "max_connections", "max_connect_errors", "wait_timeout",
        "tmp_table_size", "max_heap_table_size", "table_open_cache",
        "slow_query_log", "long_query_time", "innodb_flush_log_at_trx_commit"
    };

    private void getQuickParams(JSONObject response) {
        response.put("success", true);
        JSONObject params = new JSONObject();

        String[] paramNames = QUICK_PARAMS;

        try (Connection conn = getMysqlConnection();
             Statement stmt = conn.createStatement()) {

            for (String name : paramNames) {
                ResultSet rs = stmt.executeQuery("SHOW GLOBAL VARIABLES LIKE '" + name + "'");
                if (rs.next()) {
                    String value = rs.getString("Value");
                    // Format size values
                    if (isSize(name)) {
                        long bytes = Long.parseLong(value);
                        value = formatSize(bytes);
                    }
                    params.put(name, value);
                }
            }
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Error getting quick params", e);
            failed(response, e);
            return;
        }

        response.put("params", params);
    }

    private void getMycnfContent(JSONObject response) {
        try {
            Path path = Paths.get(myCnfPath);
            if (Files.exists(path)) {
                response.put("success", true);
                response.put("content", Files.readString(path, StandardCharsets.UTF_8));
            } else {
                refuse(response, 404, I18n.tr("server.mysqlConf.noMycnf"));
            }
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "my.cnf not read", e);
            failed(response, e);
        }
    }

    private void getVariables(JSONObject response) {
        response.put("success", true);
        JSONObject variables = new JSONObject();

        try (Connection conn = getMysqlConnection();
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SHOW GLOBAL VARIABLES")) {

            while (rs.next()) {
                variables.put(rs.getString("Variable_name"), rs.getString("Value"));
            }
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Error getting variables", e);
            failed(response, e);
        }

        response.put("variables", variables);
    }

    private void getStatus(JSONObject response) {
        response.put("success", true);
        JSONObject status = new JSONObject();

        try (Connection conn = getMysqlConnection();
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SHOW GLOBAL STATUS")) {

            while (rs.next()) {
                status.put(rs.getString("Variable_name"), rs.getString("Value"));
            }
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Error getting status", e);
            failed(response, e);
        }

        response.put("status", status);
    }

    private void getProcessList(JSONObject response) {
        response.put("success", true);
        JSONArray processes = new JSONArray();

        try (Connection conn = getMysqlConnection();
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SHOW FULL PROCESSLIST")) {

            while (rs.next()) {
                JSONObject proc = new JSONObject();
                proc.put("Id", rs.getLong("Id"));
                proc.put("User", rs.getString("User"));
                proc.put("Host", rs.getString("Host"));
                proc.put("db", rs.getString("db"));
                proc.put("Command", rs.getString("Command"));
                proc.put("Time", rs.getLong("Time"));
                proc.put("State", rs.getString("State"));
                proc.put("Info", rs.getString("Info"));
                processes.put(proc);
            }
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Error getting process list", e);
            failed(response, e);
        }

        response.put("processes", processes);
    }

    /**
     * The slow log is in /var/db/mysql, which is mysql's: whoever runs as mysql can put a link there, or a hard link
     * to a file of root's (FreeBSD allows it on the same file system). So it is read and emptied as mysql, never as
     * root: then mysql reaches only what it reaches already (as SiteFiles does with the sites, stage 0). With -G mysql
     * and a fixed environment (RunAs): without -G the command kept root's groups wheel and operator, and operator
     * reads the raw disks.
     */
    private static org.daemoxcp.web.util.Shell.Result asMysql(String... command) {
        return org.daemoxcp.web.system.RunAs.run(java.time.Duration.ofSeconds(30), "mysql", "mysql", command);
    }

    private void getSlowLog(JSONObject response, int lines) {
        response.put("path", slowLogPath);
        try {
            if (asMysql("/bin/test", "-f", slowLogPath).success()) {
                org.daemoxcp.web.util.Shell.Result tail = asMysql("/usr/bin/tail", "-n", String.valueOf(Math.max(1, Math.min(lines, 10000))), slowLogPath);
                if (!tail.success()) throw new IOException("tail: " + tail.outputTrim());
                response.put("success", true);
                response.put("content", tail.output());
            } else {
                response.put("success", true);
                response.put("content", I18n.tr("server.mysqlConf.noSlowLog"));
            }
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Slow log not read", e);
            failed(response, e);
        }
    }

    private void runSecurityCheck(JSONObject response) {
        response.put("success", true);
        JSONArray checks = new JSONArray();

        try (Connection conn = getMysqlConnection();
             Statement stmt = conn.createStatement()) {

            // Check 1: Root remote access
            ResultSet rs = stmt.executeQuery("SELECT Host FROM mysql.user WHERE User='root' AND Host NOT IN ('localhost', '127.0.0.1', '::1')");
            JSONObject check1 = new JSONObject();
            check1.put("name", I18n.tr("server.mysqlConf.sec.root"));
            check1.put("ok", !rs.next());
            check1.put("message", I18n.tr(check1.getBoolean("ok") ? "server.mysqlConf.sec.rootOk" : "server.mysqlConf.sec.rootRemote"));
            check1.put("severity", "critical");
            check1.put("fix", "remove_root_remote");
            checks.put(check1);

            // Check 2: Anonymous users
            rs = stmt.executeQuery("SELECT COUNT(*) as cnt FROM mysql.user WHERE User=''");
            JSONObject check2 = new JSONObject();
            check2.put("name", I18n.tr("server.mysqlConf.sec.anon"));
            rs.next();
            check2.put("ok", rs.getInt("cnt") == 0);
            check2.put("message", check2.getBoolean("ok") ? I18n.tr("server.mysqlConf.sec.anonOk") : I18n.trn("server.mysqlConf.sec.anonFound", rs.getInt("cnt"), java.util.Map.of()));
            check2.put("severity", "critical");
            check2.put("fix", "remove_anonymous");
            checks.put(check2);

            // Check 3: Test database
            rs = stmt.executeQuery("SHOW DATABASES LIKE 'test'");
            JSONObject check3 = new JSONObject();
            check3.put("name", I18n.tr("server.mysqlConf.sec.test"));
            check3.put("ok", !rs.next());
            check3.put("message", I18n.tr(check3.getBoolean("ok") ? "server.mysqlConf.sec.testOk" : "server.mysqlConf.sec.testFound"));
            check3.put("severity", "warning");
            check3.put("fix", "drop_test_db");
            checks.put(check3);

            // Check 4: validate_password plugin
            rs = stmt.executeQuery("SHOW VARIABLES LIKE 'validate_password%'");
            JSONObject check4 = new JSONObject();
            check4.put("name", I18n.tr("server.mysqlConf.sec.pwd"));
            check4.put("ok", rs.next());
            check4.put("message", I18n.tr(check4.getBoolean("ok") ? "server.mysqlConf.sec.pwdOn" : "server.mysqlConf.sec.pwdOff"));
            check4.put("severity", "warning");
            checks.put(check4);

            // Check 5: Binlog encryption
            rs = stmt.executeQuery("SHOW VARIABLES LIKE 'binlog_encryption'");
            JSONObject check5 = new JSONObject();
            check5.put("name", I18n.tr("server.mysqlConf.sec.binlog"));
            if (rs.next()) {
                check5.put("ok", rs.getString("Value").equalsIgnoreCase("ON"));
                check5.put("message", I18n.tr(check5.getBoolean("ok") ? "server.mysqlConf.sec.binlogOn" : "server.mysqlConf.sec.binlogOff"));
            } else {
                check5.put("ok", false);
                check5.put("message", I18n.tr("server.mysqlConf.sec.binlogNa"));
            }
            check5.put("severity", "info");
            checks.put(check5);

            // Check 6: SSL connections
            rs = stmt.executeQuery("SHOW VARIABLES LIKE 'require_secure_transport'");
            JSONObject check6 = new JSONObject();
            check6.put("name", I18n.tr("server.mysqlConf.sec.ssl"));
            if (rs.next()) {
                check6.put("ok", rs.getString("Value").equalsIgnoreCase("ON"));
                check6.put("message", I18n.tr(check6.getBoolean("ok") ? "server.mysqlConf.sec.sslOn" : "server.mysqlConf.sec.sslOff"));
            } else {
                check6.put("ok", false);
                check6.put("message", I18n.tr("server.mysqlConf.sec.sslNa"));
            }
            check6.put("severity", "warning");
            checks.put(check6);

        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Error running security check", e);
            failed(response, e);
        }

        response.put("checks", checks);
    }

    private void listBackups(JSONObject response) {
        response.put("success", true);
        JSONArray backups = new JSONArray();

        Path backupDir = Paths.get(backupFolder);
        // The folder's list closed after reading it (until 06/12/2026 it stayed open).
        try (java.util.stream.Stream<Path> list = Files.exists(backupDir) ? Files.list(backupDir) : java.util.stream.Stream.empty()) {
            list
                .filter(p -> p.toString().endsWith(".cnf") || p.toString().endsWith(".bak"))
                .sorted((a, b) -> {
                    try {
                        return Files.getLastModifiedTime(b).compareTo(Files.getLastModifiedTime(a));
                    } catch (Exception e) { return 0; }
                })
                .limit(20)
                .forEach(p -> {
                    try {
                        JSONObject backup = new JSONObject();
                        backup.put("filename", p.getFileName().toString());
                        backup.put("date", Files.getLastModifiedTime(p).toString());
                        backup.put("size", formatSize(Files.size(p)));
                        backups.put(backup);
                    } catch (Exception e) {
                        // Removed between the list and its reading: not listed.
                    }
                });
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Error listing backups", e);
            failed(response, e);
            return;
        }

        response.put("backups", backups);
    }

    // ===== POST ACTIONS =====

    private static boolean restartMysql() {
        return restarter.getAsBoolean();
    }

    private static boolean reloadMysql() {
        return reloader.getAsBoolean();
    }

    /** How long "service mysql-server restart" may take: a big buffer pool takes minutes to write out. */
    static final java.time.Duration MYSQL_SERVICE_LIMIT = java.time.Duration.ofMinutes(10);

    /** "service mysql-server restart" or "reload": true when it answered 0 within {@link #MYSQL_SERVICE_LIMIT}. */
    private static boolean mysqlService(String what) {
        org.daemoxcp.web.util.Shell.Result r = org.daemoxcp.web.util.Shell.run(MYSQL_SERVICE_LIMIT, "service", "mysql-server", what);
        if (!r.success()) LOGGER.severe("MySQL not " + what + "ed: " + (r.timedOut() ? "no answer in "
                + MYSQL_SERVICE_LIMIT.toMinutes() + " minutes" : "exit " + r.exitCode()) + ": " + r.outputTrim());
        return r.success();
    }

    private void saveQuickParams(HttpExchange exchange, String sessionId, JSONObject request, JSONObject response) {
        JSONObject params = request.getJSONObject("params");
        boolean needsRestart = request.optBoolean("restart", false);
        // Name and value end up in "SET GLOBAL name = value" (as root) and in my.cnf: only the page's parameters, and
        // values made of digits, letters and dot (128M, 0.5, ON), never a space at their ends (r4: refused, not
        // trimmed as until 06/12/2026). Before 2026, any text got through, "; DROP ..." included.
        java.util.Set<String> allowed = java.util.Set.of(QUICK_PARAMS);
        java.util.List<String> said = new java.util.ArrayList<>();
        for (String key : new java.util.TreeSet<>(params.keySet())) {
            Object raw = params.opt(key);
            if (!allowed.contains(key) || !(raw instanceof String || raw instanceof Number)
                    || !String.valueOf(raw).matches(isSize(key) ? "[0-9]{1,12}|[0-9]{1,9}[KMGkmg]" : "[A-Za-z0-9.]{1,32}")) {
                refuse(response, 400, I18n.tr("server.mysqlConfig.badParam", Map.of("name", key.matches("[a-z_]{1,64}") ? key : "?")));
                return;
            }
            said.add(key + "=" + raw);
        }
        if (said.isEmpty()) {
            refuse(response, 400, I18n.tr("server.common.missingData"));
            return;
        }
        try {
            // Read current my.cnf
            Path mycnfPath = Paths.get(myCnfPath);
            String content = Files.exists(mycnfPath) ? Files.readString(mycnfPath) : "[mysqld]\n";

            // The text before, kept: its name goes into the audit line.
            String backup = createBackup();

            // Update each parameter
            for (String key : params.keySet()) {
                String value = String.valueOf(params.get(key));
                // Convert size values
                if (isSize(key)) value = parseSize(value);
                content = updateConfigParam(content, key, value);

                // Also try SET GLOBAL for hot-reload params
                if (!needsRestart) {
                    try (Connection conn = getMysqlConnection();
                         Statement stmt = conn.createStatement()) {
                        stmt.execute("SET GLOBAL " + key + " = " + value);
                    } catch (Exception e) {
                        // Some params can't be set dynamically
                        LOGGER.log(Level.FINE, "Could not SET GLOBAL " + key, e);
                    }
                }
            }

            // Write updated config
            writeMyCnf(mycnfPath, content);

            boolean restarted = needsRestart && restartMysql();
            // Saved, and MySQL not back when it was asked to restart: said as such (until 06/12/2026 the page said "saved").
            if (needsRestart && !restarted) refuse(response, 500, I18n.tr("server.mysqlConf.savedNoRestart"));
            else response.put("success", true).put("restarted", restarted);
            ExchangeHelpers.audit(exchange, sessionId, "MYSQL_PARAMS_SAVED", String.join(" ", said) + " backup=" + backup
                    + (needsRestart ? " restarted=" + restarted : ""));
        } catch (Exception e) {
            LOGGER.log(Level.SEVERE, "Error saving quick params", e);
            failed(response, e);
        }
    }

    /**
     * my.cnf's text as the page sends it: printable ASCII, tabs and line breaks (rule r4), at most MAX_BODY. The first
     * line with another character, or 0.
     */
    static int badMycnfLine(String content) {
        String[] lines = content.split("\n", -1);
        for (int i = 0; i < lines.length; i++)
            if (!lines[i].matches("[\\x20-\\x7E\\t\\r]*")) return i + 1;
        return 0;
    }

    private void saveMycnf(HttpExchange exchange, String sessionId, JSONObject request, JSONObject response) {
        String content = request.getString("content");
        int bad = badMycnfLine(content);
        if (bad > 0) {
            refuse(response, 400, I18n.tr("server.mysqlConf.badText", Map.of("line", bad)));
            return;
        }
        try {
            // The text before, kept: its name goes into the audit line.
            String backup = createBackup();

            // Write new content
            writeMyCnf(Paths.get(myCnfPath), content);

            // Restart MySQL
            boolean restarted = restartMysql();
            // The text may have changed bind-address or port: pf follows (PfPolicy).
            pfFollows.run();

            // Until 06/12/2026 a MySQL that did not restart was "saved and restarted" on the page.
            if (restarted) response.put("success", true).put("restarted", true);
            else refuse(response, 500, I18n.tr("server.mysqlConf.savedNoRestart"));
            ExchangeHelpers.audit(exchange, sessionId, "MYSQL_MYCNF_SAVED", "bytes=" + content.length() + " backup=" + backup
                    + " restarted=" + restarted);
        } catch (Exception e) {
            LOGGER.log(Level.SEVERE, "Error saving my.cnf", e);
            failed(response, e);
        }
    }

    /**
     * The addresses MySQL accepts from outside (MysqlClients, 29/11/2026), and whether MySQL listens beyond this
     * machine (the switch): with the switch on and no address, nobody from outside.
     */
    private void getRemoteClients(JSONObject response) {
        org.json.JSONArray clients = new org.json.JSONArray();
        for (org.daemoxcp.web.system.MysqlClients.Entry e : org.daemoxcp.web.system.MysqlClients.list()) {
            JSONObject c = new JSONObject().put("address", e.address()).put("label", e.label());
            // A name: the addresses pf lets in for it now, since when (UTC), and whether its last check found none.
            if (e.isName()) c.put("name", true).put("resolved", new org.json.JSONArray(e.resolved())).put("resolvedAt", e.resolvedAt())
                    .put("failing", org.daemoxcp.web.system.MysqlClients.failing(e.address()));
            clients.put(c);
        }
        int port = org.daemoxcp.web.system.MysqlListen.remotePort();
        boolean everyone = everyoneNow.getAsBoolean();
        response.put("success", true).put("clients", clients).put("remote", port > 0).put("port", port)
                .put("everyone", everyone).put("mode", port <= 0 ? "local" : everyone ? "everyone" : "list")
                .put("max", org.daemoxcp.web.system.MysqlClients.MAX);
        // What protects a connection from outside, chosen on the MySQL TLS page: said on this page too.
        JSONObject tls = null;
        try {
            tls = tlsChoices.get();
        } catch (RuntimeException e) {
            LOGGER.log(Level.FINE, "MySQL TLS choices not read", e);
        }
        if (tls != null) response.put("tlsRequired", "required".equals(tls.optString("sslMode", "required")))
                .put("clientCertRequired", tls.optInt("requireClient", 0) == 1);
    }

    /** An address added to the list, or removed: pf's table follows at once; the audit log says who and what. */
    private void changeRemoteClients(HttpExchange exchange, String sessionId, JSONObject request, JSONObject response, boolean add) {
        String address = request.optString("address", ""), label = request.optString("label", "");
        JSONObject r = add ? org.daemoxcp.web.system.MysqlClients.add(address, label) : org.daemoxcp.web.system.MysqlClients.remove(address);
        if (!r.optBoolean("success")) {
            refuse(response, 400, I18n.tr(r.optString("errorKey", "common.unknown"), java.util.Map.of("hint", r.optString("hint", ""))));
            return;
        }
        ExchangeHelpers.audit(exchange, sessionId, add ? "MYSQL_CLIENT_ADDED" : "MYSQL_CLIENT_REMOVED",
                r.optString("address") + (add && !label.isEmpty() ? " (" + label + ")" : ""));
        getRemoteClients(response);
        response.put("success", true).put("address", r.optString("address", ""));
    }

    /**
     * Who reaches MySQL from outside (19/12/2026, the owner's choice): "local" (MySQL listens on this machine only),
     * "list" (on every address, pf lets in the list's) or "everyone" (pf lets in every address). A narrower choice is
     * put in pf's table before MySQL listens otherwise, a wider one after: in between, never more than both allow. my.cnf
     * is written and MySQL restarted only when where it listens changes. The audit log says the choice before.
     */
    private void setRemoteAccess(HttpExchange exchange, String sessionId, JSONObject request, JSONObject response) {
        // One of the three names, nothing else (r4).
        if (!(request.opt("mode") instanceof String mode) || !REMOTE_MODES.contains(mode)) {
            refuse(response, 400, I18n.tr("server.common.badRequest"));
            return;
        }
        try {
            boolean remote = !mode.equals("local"), everyone = mode.equals("everyone");
            Path mycnfPath = Paths.get(myCnfPath);
            String content = Files.exists(mycnfPath) ? Files.readString(mycnfPath) : "[mysqld]\n";
            boolean remoteBefore = org.daemoxcp.web.system.MysqlListen.listensOutside(content), everyoneBefore = everyoneNow.getAsBoolean();
            String before = !remoteBefore ? "local" : everyoneBefore ? "everyone" : "list";
            // Narrower first: everyone no more before MySQL listens otherwise.
            if (!everyone && everyoneBefore && !everyoneSet.apply(false).optBoolean("success")) {
                refuse(response, 500, I18n.tr("mysqlConf.clients.err.notSaved"));
                return;
            }
            String backup = "-";
            // In the audit line: true or false when MySQL was restarted, "unneeded" when it listens as before.
            boolean restarted = true;
            String restart = "unneeded";
            if (remote != remoteBefore) {
                backup = createBackup();
                String bind = org.daemoxcp.web.system.MysqlListen.bindFor(remote);
                writeMyCnf(mycnfPath, org.daemoxcp.web.system.MysqlListen.withCurrentComment(updateConfigParam(content, "bind-address", bind)));
                restarted = restartMysql();
                restart = String.valueOf(restarted);
            }
            // Wider last: every address only once MySQL listens as chosen.
            if (everyone && !everyoneBefore && !everyoneSet.apply(true).optBoolean("success")) {
                refuse(response, 500, I18n.tr("mysqlConf.clients.err.notSaved"));
                ExchangeHelpers.audit(exchange, sessionId, "MYSQL_REMOTE_ACCESS_SET", "mode=" + mode + " before=" + before
                        + " backup=" + backup + " restarted=" + restart + " everyone=not saved");
                return;
            }
            // pf follows: MySQL's port let in only while MySQL listens beyond this machine (PfPolicy).
            pfFollows.run();
            ExchangeHelpers.audit(exchange, sessionId, "MYSQL_REMOTE_ACCESS_SET", "mode=" + mode + " before=" + before
                    + " backup=" + backup + " restarted=" + restart);
            if (!restarted) {
                refuse(response, 500, I18n.tr("server.mysqlConf.restartFailed"));
                return;
            }
            getRemoteClients(response);
        } catch (Exception e) {
            LOGGER.log(Level.SEVERE, "Error setting who reaches MySQL from outside", e);
            failed(response, e);
        }
    }

    private void setRemoteConnections(HttpExchange exchange, String sessionId, JSONObject request, JSONObject response) {
        // True or false, nothing else (r4): "yes" is refused (JSONException, 400), never read as one of them.
        if (!(request.opt("enable") instanceof Boolean enable)) {
            refuse(response, 400, I18n.tr("server.common.badRequest"));
            return;
        }
        // Closed to other machines: "everyone" goes with it, so that opening again later means the list, not everyone.
        if (!enable && everyoneNow.getAsBoolean()) everyoneSet.apply(false);
        try {
            // "*": IPv4 and IPv6; 0.0.0.0 was IPv4 only (MysqlListen.REMOTE_ADDRESS).
            String bindAddress = org.daemoxcp.web.system.MysqlListen.bindFor(enable);

            // Read and update my.cnf
            Path mycnfPath = Paths.get(myCnfPath);
            String content = Files.exists(mycnfPath) ? Files.readString(mycnfPath) : "[mysqld]\n";

            String backup = createBackup();
            content = org.daemoxcp.web.system.MysqlListen.withCurrentComment(updateConfigParam(content, "bind-address", bindAddress));
            writeMyCnf(mycnfPath, content);

            // Restart MySQL (bind-address requires restart)
            boolean restarted = restartMysql();
            // pf follows: the MySQL port is let in only while MySQL is open to other machines (PfPolicy).
            pfFollows.run();

            if (restarted) response.put("success", true);
            else refuse(response, 500, I18n.tr("server.mysqlConf.restartFailed"));
            ExchangeHelpers.audit(exchange, sessionId, "MYSQL_REMOTE_SET", "enable=" + enable + " backup=" + backup + " restarted=" + restarted);
        } catch (Exception e) {
            LOGGER.log(Level.SEVERE, "Error setting remote connections", e);
            failed(response, e);
        }
    }

    private void fixKafkaParams(HttpExchange exchange, String sessionId, JSONObject request, JSONObject response) {
        JSONArray paramsToFix = request.getJSONArray("params");
        // Only the parameters Kafka needs, each by its name: another is refused, never skipped in silence (r4).
        java.util.List<String> names = new java.util.ArrayList<>();
        for (int i = 0; i < paramsToFix.length(); i++) {
            Object name = paramsToFix.opt(i);
            if (!(name instanceof String s) || !KAFKA_REQUIRED.containsKey(s)) {
                refuse(response, 400, I18n.tr("server.mysqlConfig.badParam", Map.of("name", name instanceof String t && t.matches("[a-z_]{1,64}") ? t : "?")));
                return;
            }
            names.add(s);
        }
        if (names.isEmpty()) {
            refuse(response, 400, I18n.tr("server.common.missingData"));
            return;
        }
        try {

            // Read and update my.cnf
            Path mycnfPath = Paths.get(myCnfPath);
            String content = Files.exists(mycnfPath) ? Files.readString(mycnfPath) : "[mysqld]\n";

            String backup = createBackup();

            for (String param : names) content = updateConfigParam(content, param, KAFKA_REQUIRED.get(param));

            writeMyCnf(mycnfPath, content);

            // Restart MySQL
            boolean restarted = restartMysql();

            if (restarted) response.put("success", true);
            else refuse(response, 500, I18n.tr("server.mysqlConf.savedNoRestart"));
            ExchangeHelpers.audit(exchange, sessionId, "MYSQL_KAFKA_FIXED", "params=" + String.join(",", names) + " backup=" + backup
                    + " restarted=" + restarted);
        } catch (Exception e) {
            LOGGER.log(Level.SEVERE, "Error fixing Kafka params", e);
            failed(response, e);
        }
    }

    private void killProcesses(HttpExchange exchange, String sessionId, JSONObject request, JSONObject response) {
        JSONArray ids = request.getJSONArray("ids");
        // A process id is a number: anything else refuses the request, never skipped in silence (r4).
        java.util.List<Long> numbers = new java.util.ArrayList<>();
        for (int i = 0; i < ids.length(); i++) {
            String id = String.valueOf(ids.get(i));
            if (!id.matches("[0-9]{1,18}") || numbers.size() >= 1000) {
                refuse(response, 400, I18n.tr("server.common.badRequest"));
                return;
            }
            numbers.add(Long.parseLong(id));
        }
        if (numbers.isEmpty()) {
            refuse(response, 400, I18n.tr("server.common.missingData"));
            return;
        }
        try {
            int killed = 0;

            try (Connection conn = getMysqlConnection();
                 Statement stmt = conn.createStatement()) {

                for (long id : numbers) {
                    try {
                        stmt.execute("KILL " + id);
                        killed++;
                    } catch (Exception e) {
                        LOGGER.log(Level.WARNING, "Could not kill process " + id, e);
                    }
                }
            }

            response.put("success", true);
            response.put("killed", killed);
            ExchangeHelpers.audit(exchange, sessionId, "MYSQL_PROCESSES_KILLED", "killed=" + killed + " of=" + numbers.size()
                    + " ids=" + idsSaid(numbers));
        } catch (Exception e) {
            LOGGER.log(Level.SEVERE, "Error killing processes", e);
            failed(response, e);
        }
    }

    /**
     * The processes' ids for the audit line, whose detail has at most 500 characters (WorkOps: in the work part a longer
     * one is not written): the first ones up to 400 characters, then "...".
     */
    static String idsSaid(List<Long> ids) {
        StringBuilder s = new StringBuilder();
        for (long id : ids) {
            String next = (s.length() == 0 ? "" : ",") + id;
            if (s.length() + next.length() > 400) return s + ",...";
            s.append(next);
        }
        return s.toString();
    }

    private void clearSlowLog(HttpExchange exchange, String sessionId, JSONObject response) {
        try {
            if (asMysql("/bin/test", "-f", slowLogPath).success()) {
                // Emptied as mysql (asMysql): never a file of root's through a link.
                org.daemoxcp.web.util.Shell.Result t = asMysql("/usr/bin/truncate", "-s", "0", slowLogPath);
                if (!t.success()) throw new IOException("truncate: " + t.outputTrim());
                response.put("success", true);
                ExchangeHelpers.audit(exchange, sessionId, "MYSQL_SLOW_LOG_CLEARED", "");
            } else {
                response.put("success", true);
                response.put("message", I18n.tr("server.mysqlConf.noLogFile"));
            }
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Slow log not emptied", e);
            failed(response, e);
        }
    }

    private void restoreBackup(HttpExchange exchange, String sessionId, JSONObject request, JSONObject response) {
        String filename = request.getString("filename");
        try {
            // One of the backups' folder, by its name, a regular file and not a link: before, "../" reached any file,
            // copied over my.cnf as root (SafeNames).
            Path backupPath;
            try {
                backupPath = org.daemoxcp.web.security.SafeNames.fileIn(Paths.get(backupFolder), filename);
            } catch (IllegalArgumentException e) {
                refuse(response, 404, I18n.tr("server.mysqlConf.noBackup"));
                return;
            }

            // Create backup of current config first
            String backup = createBackup();

            // Restore: whole, readable by mysqld (restoreMyCnf)
            String repaired = restoreMyCnf(backupPath, Paths.get(myCnfPath));
            if (repaired != null) LOGGER.info("[MysqlConfigApi] DONE: " + repaired);

            // Restart MySQL
            boolean restarted = restartMysql();

            // Until 06/12/2026 a MySQL that did not restart was "restored and restarted" on the page.
            if (restarted) response.put("success", true).put("restarted", true);
            else refuse(response, 500, I18n.tr("server.mysqlConf.savedNoRestart"));
            ExchangeHelpers.audit(exchange, sessionId, "MYSQL_MYCNF_RESTORED", "from=" + backupPath.getFileName() + " backup=" + backup
                    + " restarted=" + restarted);
        } catch (Exception e) {
            LOGGER.log(Level.SEVERE, "Error restoring backup", e);
            failed(response, e);
        }
    }

    private void validateMycnf(JSONObject request, JSONObject response) {
        String content = request.getString("content");
        int bad = badMycnfLine(content);
        if (bad > 0) {
            response.put("valid", false).put("message", I18n.tr("server.mysqlConf.badText", Map.of("line", bad)));
            return;
        }
        try {

            // Basic validation - check for [mysqld] section
            if (!content.contains("[mysqld]")) {
                response.put("valid", false);
                response.put("message", I18n.tr("server.mysqlConf.noMysqld"));
                return;
            }

            // Check for common syntax errors
            String[] lines = content.split("\n");
            for (int i = 0; i < lines.length; i++) {
                String line = lines[i].trim();
                if (line.isEmpty() || line.startsWith("#") || line.startsWith("[")) continue;

                // Check if line has valid format (key = value or key=value)
                if (!line.contains("=") && !line.startsWith("!")) {
                    response.put("valid", false);
                    response.put("message", I18n.tr("server.mysqlConf.badSyntax", java.util.Map.of("line", i + 1, "text", line)));
                    return;
                }
            }

            response.put("valid", true);

        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "my.cnf not checked", e);
            failed(response, e);
        }
    }

    // ===== HELPER METHODS =====

    /**
     * A copy of my.cnf as it is, in the backups' folder: its name (UTC in it, rule r13), or "none" without a my.cnf. A
     * second copy in the same second gets "-2", and so on: until 06/12/2026 its name was taken, Files.copy refused it and
     * the second change of a second failed.
     */
    static String createBackup() throws IOException {
        Path mycnfPath = Paths.get(myCnfPath);
        if (!Files.exists(mycnfPath)) return "none";

        Path backupDir = Paths.get(backupFolder);
        if (!Files.exists(backupDir)) {
            Files.createDirectories(backupDir);
        }

        String timestamp = java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"));
        for (int n = 1; ; n++) {
            Path backupPath = backupDir.resolve("my.cnf." + timestamp + "Z" + (n == 1 ? "" : "-" + n) + ".bak");
            try {
                // Never over a file: a name taken is refused here, and the next one is tried.
                Files.copy(mycnfPath, backupPath);
                return backupPath.getFileName().toString();
            } catch (java.nio.file.FileAlreadyExistsException taken) {
                if (n >= 100) throw taken;
            }
        }
    }

    private String updateConfigParam(String content, String key, String value) {
        // Replace key with underscores and hyphens
        String keyPattern = key.replace("_", "[_-]").replace("-", "[_-]");
        java.util.regex.Pattern pattern = java.util.regex.Pattern.compile(
            "^\\s*" + keyPattern + "\\s*=.*$",
            java.util.regex.Pattern.MULTILINE | java.util.regex.Pattern.CASE_INSENSITIVE
        );

        java.util.regex.Matcher matcher = pattern.matcher(content);
        if (matcher.find()) {
            // Replace existing
            return matcher.replaceFirst(key + " = " + value);
        } else {
            // Add to [mysqld] section
            int mysqldIndex = content.indexOf("[mysqld]");
            if (mysqldIndex >= 0) {
                int insertPos = content.indexOf("\n", mysqldIndex) + 1;
                return content.substring(0, insertPos) + key + " = " + value + "\n" + content.substring(insertPos);
            } else {
                return "[mysqld]\n" + key + " = " + value + "\n" + content;
            }
        }
    }

    private String formatUptime(long seconds) {
        long days = seconds / 86400;
        long hours = (seconds % 86400) / 3600;
        long minutes = (seconds % 3600) / 60;
        if (days > 0) return days + "d " + hours + "h";
        if (hours > 0) return hours + "h " + minutes + "m";
        return minutes + "m";
    }

    private String formatSize(long bytes) {
        if (bytes >= 1024L * 1024 * 1024) return (bytes / (1024L * 1024 * 1024)) + "G";
        if (bytes >= 1024L * 1024) return (bytes / (1024L * 1024)) + "M";
        if (bytes >= 1024L) return (bytes / 1024L) + "K";
        return bytes + "";
    }

    /**
     * Whether a quick parameter is a size, written in bytes or with K, M or G (parseSize). Its value is checked to be one
     * before anything is written: until 06/12/2026 "1.5G" got through and failed in parseSize after the backup.
     */
    static boolean isSize(String key) {
        return key.contains("size") || key.contains("buffer_pool");
    }

    private String parseSize(String size) {
        size = size.toUpperCase();
        if (size.endsWith("G")) return String.valueOf(Long.parseLong(size.replace("G", "")) * 1024L * 1024 * 1024);
        if (size.endsWith("M")) return String.valueOf(Long.parseLong(size.replace("M", "")) * 1024L * 1024);
        if (size.endsWith("K")) return String.valueOf(Long.parseLong(size.replace("K", "")) * 1024L);
        return size;
    }

    /** True when something answers at 127.0.0.1:3306 within two seconds. */
    static boolean answersOnItsPort() {
        try (java.net.Socket s = new java.net.Socket()) {
            s.connect(new java.net.InetSocketAddress("127.0.0.1", 3306), 2000);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * MySQL as root. Its failure is thrown, and the page says it by MySQL's error number (MysqlLocal.said): until
     * 06/12/2026 it was null, and the action then failed with a NullPointerException, which said nothing.
     */
    private Connection getMysqlConnection() throws java.sql.SQLException {
        // From the secrets file, in the root part and in the work part alike (the work part has no panel configuration).
        String dbPassword = org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword();
        // Over MySQL's socket, checked to be MySQL's (MysqlLocal): it counts as secure transport, so it works
        // whether require_secure_transport is ON or OFF.
        return org.daemoxcp.web.db.MysqlLocal.root(dbPassword, "mysql");
    }
}
