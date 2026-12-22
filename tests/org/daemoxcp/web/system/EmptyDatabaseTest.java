package org.daemoxcp.web.system;

import org.json.JSONObject;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.db.DatabaseManager;
import org.daemoxcp.web.webserver.WebSessions;

import java.io.OutputStream;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.daemoxcp.web.handlers.mysql.TruncateDatabaseApi;

/**
 * Emptying a panel database (the "Empty database" page).
 *
 * The mysql client used to get the root password on its command line, the database name went into
 * the queries between quotes, the client's error lines became names to drop, and the answer said
 * "emptied" even when some DROP failed. Here EmptyDatabase works against a fake MySQL that records
 * every statement; at the end the requests go through the real /api/truncate_database handler,
 * with a real session, CSRF token and panel database list.
 *
 * Run it from an empty folder containing "database/" (the SQLite path is relative):
 *   (D=$(mktemp -d) && mkdir $D/database && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.system.EmptyDatabaseTest)
 */
public class EmptyDatabaseTest {

    private static int failures = 0;
    static final PrintStream OUT = System.out;

    static void check(String what, boolean ok) {
        OUT.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failures++;
    }

    /** EmptyDatabase's log messages, collected instead of printed. */
    static final List<String> log = new ArrayList<>();
    static final Logger LOG = Logger.getLogger(EmptyDatabase.class.getName());
    static {
        LOG.setUseParentHandlers(false);
        LOG.addHandler(new Handler() {
            @Override public void publish(LogRecord r) { log.add(r.getMessage()); }
            @Override public void flush() {}
            @Override public void close() {}
        });
    }

    /** A fake MySQL: the objects by kind, the statements run, the DROPs that fail. */
    static final class FakeMysql implements EmptyDatabase.Mysql {
        final Set<String> schemas = new HashSet<>(Set.of("db_shop"));
        final Map<EmptyDatabase.Kind, List<String>> objects = new EnumMap<>(EmptyDatabase.Kind.class);
        final List<String> sql = new ArrayList<>();
        /** Names whose DROP fails, like a table another connection keeps busy. */
        final Set<String> failing = new HashSet<>();
        /** Tables someone creates while the database is being emptied: they show up at the first DROP TABLE. */
        final List<String> createdMeanwhile = new ArrayList<>();
        int opened = 0, closed = 0;
        boolean down;
        /** The list of this kind never arrives: the connection drops half way. */
        EmptyDatabase.Kind breaksAt;

        void put(EmptyDatabase.Kind kind, String... names) {
            objects.put(kind, new ArrayList<>(List.of(names)));
        }

        /** The expected DROP, written here on its own: names in backticks, inner backticks doubled. */
        static String drop(EmptyDatabase.Kind kind, String schema, String name) {
            return "DROP " + kind.name() + " IF EXISTS `" + schema.replace("`", "``") + "`.`" + name.replace("`", "``") + "`";
        }

        @Override public EmptyDatabase.Session open() throws Exception {
            if (down) throw new java.sql.SQLException("Communications link failure", "08S01", 0);
            opened++;
            return new EmptyDatabase.Session() {
                @Override public boolean exists(String schema) { return schemas.contains(schema); }

                @Override public List<String> names(EmptyDatabase.Kind kind, String schema) throws Exception {
                    if (kind == breaksAt) throw new java.sql.SQLException("Lost connection to MySQL server during query", "HY000", 2013);
                    return schemas.contains(schema) ? new ArrayList<>(objects.getOrDefault(kind, List.of())) : List.of();
                }

                @Override public void execute(String statement) throws Exception {
                    sql.add(statement);
                    for (Map.Entry<EmptyDatabase.Kind, List<String>> e : objects.entrySet()) {
                        for (String name : new ArrayList<>(e.getValue())) {
                            if (!statement.equals(drop(e.getKey(), "db_shop", name))) continue;
                            if (failing.contains(name))
                                throw new java.sql.SQLException("Lock wait timeout exceeded; try restarting transaction", "HY000", 1205);
                            e.getValue().remove(name);
                            if (e.getKey() == EmptyDatabase.Kind.TABLE && !createdMeanwhile.isEmpty()) {
                                e.getValue().addAll(createdMeanwhile);
                                createdMeanwhile.clear();
                            }
                            return;
                        }
                    }
                }

                @Override public void close() { closed++; }
            };
        }
    }

    static final Map<String, String> owners = new HashMap<>();
    static boolean registryBroken;
    static FakeMysql mysql;

    static void reset() {
        mysql = new FakeMysql();
        owners.clear();
        owners.put("db_shop", "u_shop");
        owners.put("db_lost", "u_lost");
        owners.put("mysql", "u_sneaky");
        owners.put("MYSQL", "u_sneaky");
        owners.put("sys", "u_sneaky");
        registryBroken = false;
        EmptyDatabase.mysql = mysql;
        EmptyDatabase.registry = db -> {
            if (registryBroken) throw new java.sql.SQLException("database is locked");
            return owners.get(db);
        };
    }

    /**
     * The confirmation phrase the page shows. It is not a translated text: the panel writes it
     * the same in every language (EmptyDatabase.confirmation() and the page script), so it is
     * pinned here as it is, once.
     */
    static final String CONFIRMATION = "EMPTY DATABASE db_shop OF USER u_shop";

    /** The same phrase for another database and user: CONFIRMATION with those two words changed. */
    static String confirmationFor(String database, String owner) {
        String[] words = CONFIRMATION.split(" ");
        words[2] = database;
        words[5] = owner;
        return String.join(" ", words);
    }

    static EmptyDatabase.Result empty(String database, String confirmation) {
        return EmptyDatabase.run(database, confirmation, "admin");
    }

    static String error(EmptyDatabase.Result r) {
        return r.body().optString("error", "");
    }

    public static void main(String[] args) throws Exception {
        EmptyDatabase.Registry realRegistry = EmptyDatabase.registry;
        I18n.setCurrent("en");
        names();
        refusals();
        emptying();
        whenSomethingGoesWrong();
        italian();
        handler(realRegistry);
        OUT.println(failures == 0 ? "\nAll checks passed." : "\nFailed checks: " + failures);
        if (failures > 0) System.exit(1);
    }

    static void names() {
        OUT.println("== Names in backticks ==");
        check("a backtick in the name is doubled", EmptyDatabase.quote("a`b").equals("`a``b`"));
        check("a name trying to close the backtick stays a name",
                EmptyDatabase.dropStatement(EmptyDatabase.Kind.TABLE, "db_shop", "x`; DROP DATABASE mysql; -- ")
                        .equals("DROP TABLE IF EXISTS `db_shop`.`x``; DROP DATABASE mysql; -- `"));
        check("quotes and backslashes do not matter inside backticks",
                EmptyDatabase.dropStatement(EmptyDatabase.Kind.VIEW, "db_shop", "it's\\")
                        .equals("DROP VIEW IF EXISTS `db_shop`.`it's\\`"));
        check("the confirmation phrase is the page's one",
                EmptyDatabase.confirmation("db_shop", "u_shop").equals(CONFIRMATION));
        check("for logs: no line breaks, and not too long",
                EmptyDatabase.printable("a\nbé", 10).equals("a?b?")
                        && EmptyDatabase.printable("x".repeat(20), 5).equals("xxxxx..."));
    }

    static void refusals() {
        OUT.println("\n== Refusals before touching MySQL ==");
        reset();
        EmptyDatabase.Result r;

        r = empty("", CONFIRMATION);
        check("empty name: 400", r.status() == 400 && error(r).equals(I18n.tr("server.db.nameRequired")));
        for (String name : List.of("db_shop' OR '1'='1", "db'shop", "db-shop", "db shop", "db_shop\n", "ab", "a".repeat(65), "dbé_shop")) {
            r = empty(name, confirmationFor(name, "u_shop"));
            check("invalid name " + EmptyDatabase.printable(name, 20) + ": 400",
                    r.status() == 400 && error(r).equals(I18n.tr("server.truncate.badName")));
        }
        for (String name : List.of("mysql", "MYSQL", "sys")) {
            r = empty(name, confirmationFor(name, "u_sneaky"));
            check("\"" + name + "\", even if it is in the list: 403", r.status() == 403
                    && error(r).equals(I18n.tr("server.truncate.systemDb", Map.of("name", name))));
        }
        r = empty("performance_schema", confirmationFor("performance_schema", "x"));
        check("performance_schema: 403", r.status() == 403);
        r = empty("db_unknown", confirmationFor("db_unknown", "u_shop"));
        check("database not in the panel list: 404", r.status() == 404 && error(r).equals(I18n.tr("server.truncate.notInPanel")));
        registryBroken = true;
        r = empty("db_shop", CONFIRMATION);
        check("panel list unreadable: 500", r.status() == 500 && error(r).equals(I18n.tr("server.truncate.listUnreadable")));
        registryBroken = false;
        for (String confirmation : new String[] { CONFIRMATION.toLowerCase(Locale.ROOT),
                confirmationFor("db_shop", "u_blog"), CONFIRMATION + " ", "", null }) {
            r = empty("db_shop", confirmation);
            check("wrong confirmation (" + EmptyDatabase.printable(confirmation, 45) + "): 400",
                    r.status() == 400 && error(r).equals(I18n.tr("server.truncate.badConfirm")));
        }
        check("in all these cases MySQL was not even opened", mysql.opened == 0 && mysql.sql.isEmpty());

        r = empty("db_lost", confirmationFor("db_lost", "u_lost"));
        check("in the list but not in MySQL: 404, no statements, connection closed",
                r.status() == 404 && error(r).contains("db_lost") && mysql.sql.isEmpty() && mysql.opened == 1 && mysql.closed == 1);
    }

    static void emptying() {
        OUT.println("\n== Emptying ==");
        reset();
        mysql.put(EmptyDatabase.Kind.EVENT, "cleanup");
        mysql.put(EmptyDatabase.Kind.TRIGGER, "trg`1");
        mysql.put(EmptyDatabase.Kind.VIEW, "v; DROP DATABASE mysql; --");
        mysql.put(EmptyDatabase.Kind.PROCEDURE, "it's");
        mysql.put(EmptyDatabase.Kind.FUNCTION, "f\\x");
        mysql.put(EmptyDatabase.Kind.TABLE, "orders", "customers", "a`b`c", "ünïcode");
        EmptyDatabase.Result r = empty("db_shop", CONFIRMATION);
        JSONObject b = r.body();
        check("200 and success", r.status() == 200 && b.getBoolean("success"));
        check("the statements, in order and with names in backticks", mysql.sql.equals(List.of(
                "SET SESSION lock_wait_timeout = 10",
                "DROP EVENT IF EXISTS `db_shop`.`cleanup`",
                "DROP TRIGGER IF EXISTS `db_shop`.`trg``1`",
                "DROP VIEW IF EXISTS `db_shop`.`v; DROP DATABASE mysql; --`",
                "DROP PROCEDURE IF EXISTS `db_shop`.`it's`",
                "DROP FUNCTION IF EXISTS `db_shop`.`f\\x`",
                "SET FOREIGN_KEY_CHECKS = 0",
                "DROP TABLE IF EXISTS `db_shop`.`orders`",
                "DROP TABLE IF EXISTS `db_shop`.`customers`",
                "DROP TABLE IF EXISTS `db_shop`.`a``b``c`",
                "DROP TABLE IF EXISTS `db_shop`.`ünïcode`",
                "SET FOREIGN_KEY_CHECKS = 1")));
        check("a single connection, closed: FOREIGN_KEY_CHECKS applies to the table DROPs",
                mysql.opened == 1 && mysql.closed == 1);
        check("the counts by kind and the total", b.getInt("events_dropped") == 1 && b.getInt("triggers_dropped") == 1
                && b.getInt("views_dropped") == 1 && b.getInt("procedures_dropped") == 1
                && b.getInt("functions_dropped") == 1 && b.getInt("tables_dropped") == 4 && b.getInt("total_dropped") == 9);
        check("nothing is left in the fake database", mysql.objects.values().stream().allMatch(List::isEmpty));
        check("the log says who emptied it and how many objects",
                log.get(log.size() - 1).startsWith("Database db_shop emptied by admin: 9 objects dropped"));

        reset();
        mysql.put(EmptyDatabase.Kind.EVENT, "cleanup");
        r = empty("db_shop", CONFIRMATION);
        check("without tables FOREIGN_KEY_CHECKS is left alone", r.status() == 200
                && mysql.sql.equals(List.of("SET SESSION lock_wait_timeout = 10", "DROP EVENT IF EXISTS `db_shop`.`cleanup`")));

        reset();
        r = empty("db_shop", CONFIRMATION);
        check("database already empty: 200 and zero objects", r.status() == 200 && r.body().getInt("total_dropped") == 0
                && r.body().getInt("tables_dropped") == 0 && mysql.sql.size() == 1);
    }

    static void whenSomethingGoesWrong() {
        OUT.println("\n== When something goes wrong ==");
        reset();
        mysql.put(EmptyDatabase.Kind.TABLE, "orders", "locked", "customers");
        mysql.failing.add("locked");
        EmptyDatabase.Result r = empty("db_shop", CONFIRMATION);
        check("a DROP fails: 502, success false, and the answer says so", r.status() == 502 && !r.body().getBoolean("success")
                && error(r).startsWith(I18n.trn("server.truncate.someFailed", 1, Map.of("list", "TABLE `locked` (MySQL error 1205, SQLSTATE HY000)"))) && !error(r).contains("Lock wait"));
        check("it goes on with the others and counts only what was dropped",
                mysql.sql.contains("DROP TABLE IF EXISTS `db_shop`.`customers`")
                        && r.body().getInt("tables_dropped") == 2 && r.body().getInt("total_dropped") == 2);
        check("the foreign key checks are switched back on anyway",
                mysql.sql.get(mysql.sql.size() - 1).equals("SET FOREIGN_KEY_CHECKS = 1"));

        reset();
        mysql.put(EmptyDatabase.Kind.TABLE, "t1", "t2", "t3", "t4", "t5", "t6", "t7");
        mysql.failing.addAll(List.of("t1", "t2", "t3", "t4", "t5", "t6", "t7"));
        r = empty("db_shop", CONFIRMATION);
        String e = error(r);
        check("seven failed DROPs: the right number, five listed and then dots",
                e.startsWith(I18n.trn("server.truncate.someFailed", 7, Map.of("list", ""))) && e.split("TABLE `", -1).length - 1 == 5
                        && e.endsWith("; ...") && r.body().getInt("total_dropped") == 0);

        reset();
        mysql.put(EmptyDatabase.Kind.TABLE, "broken\nINFO: all good");
        mysql.failing.add("broken\nINFO: all good");
        log.clear();
        r = empty("db_shop", CONFIRMATION);
        check("a name with a line break does not reach the message as it is",
                error(r).contains("`broken?INFO: all good`") && !error(r).contains("\n"));
        check("nor the log, where it would forge a line", !log.isEmpty() && log.stream().noneMatch(m -> m.contains("\n")));

        reset();
        mysql.put(EmptyDatabase.Kind.TABLE, "orders", "customers");
        mysql.createdMeanwhile.add("fresh");
        r = empty("db_shop", CONFIRMATION);
        check("a table created meanwhile: 409, and it does not say emptied", r.status() == 409
                && !r.body().getBoolean("success") && error(r).startsWith(I18n.trn("server.truncate.leftover", 1, Map.of()))
                && r.body().getInt("tables_dropped") == 2);

        reset();
        mysql.down = true;
        r = empty("db_shop", CONFIRMATION);
        check("MySQL does not answer: 502 with its SQLSTATE, never its words (rule r19)", r.status() == 502 && !r.body().getBoolean("success")
                && error(r).equals(I18n.tr("server.truncate.mysqlError", Map.of("error", "SQLSTATE 08S01")))
                && r.body().getInt("total_dropped") == 0);

        reset();
        mysql.put(EmptyDatabase.Kind.EVENT, "cleanup");
        mysql.put(EmptyDatabase.Kind.TABLE, "orders");
        mysql.breaksAt = EmptyDatabase.Kind.TABLE;
        r = empty("db_shop", CONFIRMATION);
        check("the connection drops half way: 502, counting what was already dropped", r.status() == 502
                && r.body().getInt("events_dropped") == 1 && r.body().getInt("total_dropped") == 1
                && error(r).equals(I18n.tr("server.truncate.mysqlError", Map.of("error", "MySQL error 2013, SQLSTATE HY000")))
                && !error(r).contains("Lost connection") && mysql.closed == 1);
    }

    static void italian() {
        OUT.println("\n== In Italian ==");
        I18n.setCurrent("it");
        try {
            reset();
            check("invalid name", error(empty("db'x", "")).equals(I18n.t("it", "server.truncate.badName")));
            mysql.put(EmptyDatabase.Kind.TABLE, "locked");
            mysql.failing.add("locked");
            check("a failed DROP", error(empty("db_shop", CONFIRMATION))
                    .startsWith(I18n.t("it", "server.truncate.someFailed.one", Map.of("list", "TABLE `locked`"))));
            reset();
            mysql.put(EmptyDatabase.Kind.TABLE, "orders");
            mysql.createdMeanwhile.addAll(List.of("fresh1", "fresh2"));
            check("two objects left", error(empty("db_shop", CONFIRMATION))
                    .startsWith(I18n.t("it", "server.truncate.leftover.other", Map.of("n", 2))));
        } finally {
            I18n.setCurrent("en");
        }
    }

    static void handler(EmptyDatabase.Registry realRegistry) throws Exception {
        OUT.println("\n== The real /api/truncate_database handler ==");
        PrintStream out = System.out;
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        Main.dbManager = new DatabaseManager();
        if (Main.dbManager.check_tables() < 2) { Main.dbManager.create_tables(); Main.dbManager.insert_data_default(); }
        Main.sessionsManager = new WebSessions();
        String sid = (String) Main.sessionsManager.Add_Session(FakeExchange.UA, FakeExchange.IP)[1];
        Main.sessionsManager.setUsername(sid, "admin");
        Main.dbManager.insertMysqlUser("u_shop", "test", "db_shop", "");
        String prefix;
        try (var rs = Main.dbManager.get_data_config()) { rs.next(); prefix = rs.getString("panel_sessions_prefix"); }
        System.setOut(out);
        FakeExchange.cookie = prefix + "=" + sid;
        String csrf = Main.sessionsManager.getCsrfToken(sid);

        reset();
        EmptyDatabase.registry = realRegistry;
        mysql.put(EmptyDatabase.Kind.TABLE, "orders", "customers");
        TruncateDatabaseApi h = new TruncateDatabaseApi();
        FakeExchange.auditTable();
        FakeExchange s;
        JSONObject right = new JSONObject().put("database", "db_shop").put("confirm_text", CONFIRMATION);

        s = FakeExchange.run(h, new FakeExchange("POST", "/api/truncate_database", right.toString()).withToken(csrf));
        check("no session: 401", s.status == 401 && !s.json().getBoolean("success"));
        s = post(h, right.toString(), "wrong");
        check("wrong CSRF token: 403", refused(s, 403, I18n.tr("server.common.invalidToken")));
        s = FakeExchange.run(h, new FakeExchange("POST", "/api/truncate_database",
                new JSONObject(right.toString()).put("csrf_token", csrf).toString()).withCookie());
        check("the token in the body as before 06/12/2026: 403", refused(s, 403, I18n.tr("server.common.invalidToken")));
        s = FakeExchange.run(h, new FakeExchange("GET", "/api/truncate_database", null).withCookie().withToken(csrf));
        check("GET: 405 with Allow", refused(s, 405, I18n.tr("server.common.methodNotAllowed")) && "POST".equals(s.responseHeaders.getFirst("Allow")));
        s = post(h, "x".repeat(3000), csrf);
        check("body too large: 413", refused(s, 413, I18n.tr("server.common.tooLarge")));
        s = post(h, "{not json", csrf);
        check("body that is not JSON: 400", refused(s, 400, I18n.tr("server.common.badRequest")));
        s = post(h, new JSONObject().put("database", "db_shop' OR '1'='1").put("confirm_text", "x").toString(), csrf);
        check("the old name with a quote: 400", s.status == 400 && !s.json().optBoolean("success", true) && s.json().has("error"));
        s = post(h, new JSONObject().put("database", "db_other").put("confirm_text", confirmationFor("db_other", "u_shop")).toString(), csrf);
        check("a database the real panel list does not have: 404", s.status == 404);
        check("so far MySQL was not opened, and no line written", mysql.opened == 0 && mysql.sql.isEmpty()
                && FakeExchange.audit("MYSQL_DB_EMPTIED").isEmpty());

        s = post(h, right.toString(), csrf);
        JSONObject b = s.json();
        check("right request: 200, JSON with its charset, no-store, the fields the page reads", s.status == 200
                && "no-store".equals(s.responseHeaders.getFirst("Cache-Control"))
                && "application/json; charset=utf-8".equals(s.responseHeaders.getFirst("Content-Type")) && b.getBoolean("success")
                && b.getInt("tables_dropped") == 2 && b.getInt("total_dropped") == 2 && b.has("events_dropped")
                && b.has("triggers_dropped") && b.has("views_dropped") && b.has("procedures_dropped") && b.has("functions_dropped"));
        check("the database user comes from the real list (the confirmation phrase has u_shop)",
                mysql.sql.contains("DROP TABLE IF EXISTS `db_shop`.`orders`"));
        List<String> lines = FakeExchange.audit("MYSQL_DB_EMPTIED");
        check("  one line in the audit log: who, which database, how many went, whether all did (rule r22): " + lines,
                lines.size() == 1 && lines.get(0).equals("admin|database=db_shop dropped=2 success=true|" + FakeExchange.IP));

        // A drop that fails: the page gets a 502 and the counts, and the line says so.
        mysql.put(EmptyDatabase.Kind.TABLE, "orders", "locked");
        mysql.failing.add("locked");
        s = post(h, right.toString(), csrf);
        lines = FakeExchange.audit("MYSQL_DB_EMPTIED");
        check("  a drop that fails: its line says how many went and success=false: " + lines, lines.size() == 2
                && lines.get(1).equals("admin|database=db_shop dropped=1 success=false|" + FakeExchange.IP) && s.status == 502
                && !s.json().optBoolean("success", true));
    }

    static FakeExchange post(TruncateDatabaseApi h, String body, String token) throws Exception {
        return FakeExchange.run(h, new FakeExchange("POST", "/api/truncate_database", body).withCookie().withToken(token));
    }

    /** A refusal in the pages' shape: the status and {"success": false, "error": the text}. */
    static boolean refused(FakeExchange s, int status, String text) {
        JSONObject j = s.json();
        return s.status == status && j.length() == 2 && !j.optBoolean("success", true) && text.equals(j.optString("error"));
    }
}
