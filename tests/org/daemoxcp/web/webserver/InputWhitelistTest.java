package org.daemoxcp.web.webserver;

import org.json.JSONObject;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.db.DatabaseManager;
import org.daemoxcp.web.system.FakeExchange;

import java.io.OutputStream;
import java.io.PrintStream;
import java.sql.ResultSet;
import org.daemoxcp.web.handlers.kafka.KafkaApi;
import org.daemoxcp.web.handlers.mysql.MysqlConfigApi;

/**
 * What reaches MySQL from a request: names that go into a JDBC URL or a Debezium config, and the
 * MySQL configuration page's quick parameters.
 *
 * Before, the database name of a Kafka connector went into "jdbc:mysql://host:port/" + name (a "?"
 * added driver options such as allowLoadLocalInfile) and into the text of the queries; the quick
 * parameters went into "SET GLOBAL name = value", run as root, with any name and any value.
 *
 * Run it from an empty directory that holds "database/" (the SQLite path is relative):
 *   (D=$(mktemp -d) && mkdir $D/database && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.webserver.InputWhitelistTest)
 */
public class InputWhitelistTest {

    private static int failures = 0;
    static final PrintStream OUT = System.out;

    static void check(String what, boolean ok) {
        OUT.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failures++;
    }

    static String params(String base, String host, int port, String user, String db, String prefix, String ssl) {
        return KafkaApi.connectorParamsError(base, host, port, user, db, prefix, ssl);
    }

    public static void main(String[] args) throws Exception {
        OUT.println("== Kafka connector: connection parameters on a whitelist ==");
        check("a normal connector passes", params("shop-cdc", "localhost", 3306, "u_shop", "db_shop", "db_shop", "preferred") == null);
        check("a remote host with a dotted name passes", params("shop", "db1.example.net", 3307, "cdc.user", "shop_2024", "shop.events", "required") == null);
        check("a database name that adds JDBC options: refused",
                "server.kafka.param.database".equals(params("shop", "localhost", 3306, "u", "db?allowLoadLocalInfile=true", "p", "preferred")));
        check("a database name with a quote: refused",
                "server.kafka.param.database".equals(params("shop", "localhost", 3306, "u", "db' OR '1'='1", "p", "preferred")));
        check("an empty database name: refused", "server.kafka.param.database".equals(params("shop", "localhost", 3306, "u", "", "p", "preferred")));
        check("a host with a path or options: refused",
                "server.kafka.param.host".equals(params("shop", "evil.example/x?autoDeserialize=true", 3306, "u", "db", "p", "preferred")));
        check("port 0 and port 70000: refused",
                "server.kafka.param.port".equals(params("shop", "localhost", 0, "u", "db", "p", "preferred"))
                && "server.kafka.param.port".equals(params("shop", "localhost", 70000, "u", "db", "p", "preferred")));
        check("a user with a backtick: refused", "server.kafka.param.user".equals(params("shop", "localhost", 3306, "u`x", "db", "p", "preferred")));
        check("a connector name with a slash: refused", "server.kafka.param.name".equals(params("../x", "localhost", 3306, "u", "db", "p", "preferred")));
        check("a topic prefix with a space: refused", "server.kafka.param.topicPrefix".equals(params("shop", "localhost", 3306, "u", "db", "a b", "preferred")));
        check("an SSL mode that is not one of MySQL's: refused", "server.kafka.param.sslMode".equals(params("shop", "localhost", 3306, "u", "db", "p", "none&x=1")));
        check("non-ASCII letters in a name: refused", "server.kafka.param.database".equals(params("shop", "localhost", 3306, "u", "dàtabase", "p", "preferred")));
        check("validMysqlName: 64 characters yes, 65 no",
                SSLWebServer.validMysqlName("a".repeat(64)) && !SSLWebServer.validMysqlName("a".repeat(65)));

        OUT.println("\n== MySQL configuration: quick parameters ==");
        PrintStream real = System.out;
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        Main.dbManager = new DatabaseManager();
        if (Main.dbManager.check_tables() < 2) { Main.dbManager.create_tables(); Main.dbManager.insert_data_default(); }
        Main.sessionsManager = new WebSessions();
        String sid = (String) Main.sessionsManager.Add_Session(FakeExchange.UA, FakeExchange.IP)[1];
        String prefix;
        try (ResultSet rs = Main.dbManager.get_data_config()) { rs.next(); prefix = rs.getString("panel_sessions_prefix"); }
        System.setOut(real);
        I18n.setCurrent("en");
        FakeExchange.cookie = prefix + "=" + sid;

        String[][] bad = {
            { "max_connections", "100; DROP DATABASE mysql" },
            { "max_connections", "100\ninit_file=/tmp/x.sql" },
            { "secure_file_priv", "''" },
            { "init_connect", "x" },
            { "wait_timeout = 1, GLOBAL general_log", "1" },
        };
        for (String[] b : bad) {
            String csrf = Main.sessionsManager.getCsrfToken(sid);
            FakeExchange ex = FakeExchange.run(new MysqlConfigApi(), new FakeExchange("POST", "/mysql_config_api",
                    new JSONObject().put("action", "save_params")
                            .put("params", new JSONObject().put(b[0], b[1])).toString()).withCookie().withToken(csrf));
            JSONObject r = ex.json();
            check("\"" + b[0].replace("\n", "\\n") + "\" = \"" + b[1].replace("\n", "\\n") + "\": refused before anything is written (400)",
                    ex.status == 400 && !r.optBoolean("success") && r.optString("error").startsWith("Parameter not allowed or invalid value"));
        }

        // A MySQL password changed only for a user the panel made for that database, checked before MySQL is touched:
        // until 28/11/2026 the ALTER USER ran first, so any account `x`@'%' got the new password and the page said
        // "error" (measured on the VM). This test's panel has no MySQL password, so a request that went on would fail
        // at the connection, with another answer.
        {
            String sid2 = (String) Main.sessionsManager.Add_Session(FakeExchange.UA, FakeExchange.IP)[1];
            String prefix2;
            try (ResultSet rs = Main.dbManager.get_data_config()) { rs.next(); prefix2 = rs.getString("panel_sessions_prefix"); }
            FakeExchange.cookie = prefix2 + "=" + sid2;
            FakeExchange ch = FakeExchange.run(new org.daemoxcp.web.handlers.mysql.ChangeMysqlUserPassword(), new FakeExchange("POST",
                    "/change_mysql_user", new JSONObject().put("username", "outsider").put("database", "nodb")
                            .put("newPassword", "HijackedPass456").toString()).withCookie().withToken(Main.sessionsManager.getCsrfToken(sid2)));
            check("the password of a MySQL user the panel did not make for that database: 404, MySQL never reached",
                    ch.status == 404 && ch.json().optString("error").equals(I18n.tr("server.db.notPanelUser")));
        }

        OUT.println(failures == 0 ? "\nAll checks passed." : "\nFailed checks: " + failures);
        if (failures > 0) System.exit(1);
    }
}
