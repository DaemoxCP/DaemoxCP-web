package org.daemoxcp.web.system;

import org.json.JSONObject;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.content.Assets;
import org.daemoxcp.web.content.PanelContent;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.security.DataCrypto;
import org.daemoxcp.web.db.DatabaseManager;
import org.daemoxcp.web.webserver.WebSessions;

import java.io.OutputStream;
import java.io.PrintStream;
import java.sql.ResultSet;
import java.sql.Statement;
import org.daemoxcp.web.handlers.kafka.KafkaApi;
import org.daemoxcp.web.handlers.kafka.KafkaEventStream;
import org.daemoxcp.web.handlers.mysql.ListMysqlUsersDatabases;

/**
 * The Kafka operations that report progress (EventSource) and the MySQL passwords around them.
 *
 * Before, the page opened /kafka_sse?action=createConnector&dbPassword=... : the password of the
 * database user travelled in the URL, so it ended up in the browser history, in the access logs of
 * nginx and Cloudflare, in the Referer. The SSE handler also answered any Origin (CORS reflected).
 * Now the parameters go with a POST (/kafka_api, action stream_start, CSRF token in the header);
 * the server keeps them and gives back a one-time id, bound to the session, valid two minutes:
 * the URL carries only that. The password of a panel MySQL user is not even sent by the page, and since
 * the security review of 01/12/2026 (F11) the server adds it to nothing: a connector to this machine logs in
 * with a user of its own.
 *
 * Run it from an empty directory that holds "database/" (the SQLite path is relative):
 *   (D=$(mktemp -d) && mkdir $D/database && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.system.KafkaStreamTest)
 */
public class KafkaStreamTest {

    private static int failures = 0;
    static final PrintStream OUT = System.out;

    static void check(String what, boolean ok) {
        OUT.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failures++;
    }

    static FakeExchange api(JSONObject body, String csrf) throws Exception {
        FakeExchange ex = new FakeExchange("POST", "/kafka_api", body.toString()).withCookie();
        if (csrf != null) ex.requestHeaders.set("X-CSRF-Token", csrf);
        return FakeExchange.run(new KafkaApi(), ex);
    }

    static FakeExchange sse(String query) throws Exception {
        return FakeExchange.run(new KafkaEventStream(), new FakeExchange("GET", "/kafka_sse" + query, null).withCookie());
    }

    /** The data of the first SSE event of the response. */
    static JSONObject event(FakeExchange ex) {
        String t = ex.text();
        int i = t.indexOf("data: ");
        return i < 0 ? new JSONObject() : new JSONObject(t.substring(i + 6, t.indexOf('\n', i)));
    }

    public static void main(String[] args) throws Exception {
        PrintStream real = System.out;
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        Main.dbManager = new DatabaseManager();
        if (Main.dbManager.check_tables() < 2) { Main.dbManager.create_tables(); Main.dbManager.insert_data_default(); }
        Main.dbManager.ensureAuthTablesExist();
        // The audit log's table, as the panel has it: without it every line of this run was lost in silence (until
        // 06/12/2026 the two lines of the presets below were "not saved" and no check saw it).
        FakeExchange.auditTable();
        Main.sessionsManager = new WebSessions();
        String sid = (String) Main.sessionsManager.Add_Session(FakeExchange.UA, FakeExchange.IP)[1];
        String other = (String) Main.sessionsManager.Add_Session(FakeExchange.UA, FakeExchange.IP)[1];
        String prefix;
        try (ResultSet rs = Main.dbManager.get_data_config()) { rs.next(); prefix = rs.getString("panel_sessions_prefix"); }
        System.setOut(real);
        I18n.setCurrent("en");
        String csrf = Main.sessionsManager.getCsrfToken(sid);
        FakeExchange.cookie = prefix + "=" + sid;

        OUT.println("== MySQL user passwords: encrypted in the panel database, never sent back ==");
        Main.dbManager.insertMysqlUser("u_shop", "Shop-Pw-9", "db_shop", "");
        String stored;
        try (Statement st = Main.dbManager.get_connection().createStatement();
             ResultSet rs = st.executeQuery("SELECT password FROM mysql_users WHERE username = 'u_shop'")) {
            rs.next();
            stored = rs.getString(1);
        }
        check("stored as AES-GCM ciphertext, not as text", DataCrypto.isEncrypted(stored) && !stored.contains("Shop-Pw-9"));
        check("the server can still read it for its own use", "Shop-Pw-9".equals(Main.dbManager.mysqlUserPassword("u_shop", "db_shop")));
        FakeExchange list = FakeExchange.run(new ListMysqlUsersDatabases(), new FakeExchange("GET", "/get_mysql_user_db_list", null).withCookie());
        check("the list of users for the page: the user is there, the password is not",
                list.status == 200 && list.text().contains("u_shop") && !list.text().contains("Shop-Pw-9") && !list.text().contains(stored));

        // Security review 01/12/2026, F11: the server no longer adds a site user's password to a request. A connector to
        // this machine logs in with a user of its own, so it served only a preset, which kept it when its host was then
        // changed to another machine, and the connector sent it there. The two steps of that, through the API:
        Main.dbManager.ownsKafka = true;
        JSONObject savedLocal = new JSONObject().put("action", "save_preset").put("presetName", "f11 shop").put("dbHost", "localhost")
                .put("dbPort", "3306").put("dbUser", "u_shop").put("dbName", "db_shop").put("sslMode", "preferred");
        FakeExchange s1 = api(savedLocal, csrf);
        JSONObject p1 = Main.dbManager.getKafkaPreset("f11 shop");
        check("a preset for this machine with a site's user: saved with no password, none added by the server",
                s1.status == 200 && s1.json().optBoolean("success") && p1 != null && !p1.optBoolean("hasPassword")
                        && "".equals(p1.optString("dbPassword")));
        FakeExchange s2 = api(new JSONObject(savedLocal.toString()).put("dbHost", "db.example.net").put("sslMode", "verify_ca"), csrf);
        JSONObject p2 = Main.dbManager.getKafkaPreset("f11 shop");
        check("  saved again for another machine: no password to send there",
                s2.status == 200 && p2 != null && "db.example.net".equals(p2.optString("dbHost")) && "".equals(p2.optString("dbPassword")));
        check("  and the site user's password is nowhere in the presets' table",
                Main.dbManager.kafkaRows("kafka_presets").stream().noneMatch(r -> r.toString().contains("Shop-Pw-9")
                        || org.daemoxcp.web.security.DataCrypto.reveal(r.optString("db_password")).contains("Shop-Pw-9")));
        java.util.List<String> savedLines = FakeExchange.audit("KAFKA_PRESET_SAVED"), changedLines = FakeExchange.audit("KAFKA_PRESET_CHANGED");
        check("  the two in the audit log, saved then changed, no password in either (" + savedLines + " " + changedLines + ")",
                savedLines.size() == 1 && changedLines.size() == 1 && savedLines.get(0).contains("f11 shop")
                        && (savedLines + "" + changedLines).indexOf("Shop-Pw-9") < 0);
        Main.dbManager.deleteKafkaPreset("f11 shop");
        Main.dbManager.ownsKafka = false;

        OUT.println("\n== stream_start: the parameters go with a POST ==");
        JSONObject start = new JSONObject().put("action", "stream_start").put("streamAction", "createFromPreset")
                .put("params", new JSONObject().put("preset", "nope"));
        check("without the CSRF token: 403", api(start, null).status == 403);
        check("with a wrong token: 403", api(start, "x".repeat(64)).status == 403);
        FakeExchange noCookie = FakeExchange.run(new KafkaApi(), new FakeExchange("POST", "/kafka_api", start.toString()));
        check("without the session: 401", noCookie.status == 401);
        FakeExchange unknown = api(new JSONObject().put("action", "stream_start").put("streamAction", "rm -rf /").put("params", new JSONObject()), csrf);
        check("an operation that is not one of the three: 400, said, no id", unknown.status == 400 && !unknown.json().optBoolean("success")
                && !unknown.json().has("job") && I18n.tr("server.common.unknownRequest").equals(unknown.json().optString("error")));
        FakeExchange notText = api(new JSONObject().put("action", "stream_start").put("streamAction", 7).put("params", new JSONObject()), csrf);
        check("  one that is not a text: the same", notText.status == 400 && !notText.json().has("job")
                && I18n.tr("server.common.unknownRequest").equals(notText.json().optString("error")));
        for (Object bad : new Object[]{"preset=x", 5, new org.json.JSONArray().put("x"), true}) {
            FakeExchange badParams = api(new JSONObject().put("action", "stream_start").put("streamAction", "createFromPreset").put("params", bad), csrf);
            check("  parameters that are not an object (" + bad + "): 400, said, no id", badParams.status == 400 && !badParams.json().has("job")
                    && I18n.tr("server.kafka.stream.badParams").equals(badParams.json().optString("error")));
        }
        FakeExchange ok = api(start, csrf);
        String job = ok.json().optString("job");
        check("the right POST: an id of 64 hex characters, nothing else from the request in it",
                ok.json().optBoolean("success") && job.matches("[0-9a-f]{64}"));

        OUT.println("\n== /kafka_sse: only the id, once, from the same session ==");
        check("the old URL with the parameters and no id: nothing done, \"expired\"",
                event(sse("?action=createConnector&dbHost=localhost&dbUser=u&dbPassword=Secret-1")).optString("error").equals(I18n.tr("server.kafka.streamExpired")));
        check("an invented id: \"expired\"", event(sse("?job=" + "0".repeat(64))).optString("error").equals(I18n.tr("server.kafka.streamExpired")));
        FakeExchange.cookie = prefix + "=" + other;
        check("the id from another session: refused", event(sse("?job=" + job)).optString("error").equals(I18n.tr("server.kafka.streamExpired")));
        FakeExchange.cookie = prefix + "=" + sid;
        FakeExchange run = sse("?job=" + job);
        // A creation runs in the work part since ROOT-REDUCTION.md stage 4b; none runs in this test, so the stream says
        // why it is not available, in the page's words, after root's own checks let it through.
        check("... and that did not burn it: the session that asked opens it (a creation goes to the work part, not running"
                + " here: " + event(run).optString("error") + ")",
                run.status == 200 && "text/event-stream; charset=utf-8".equals(run.responseHeaders.getFirst("Content-Type"))
                && "no-store".equals(run.responseHeaders.getFirst("Cache-Control"))
                && !event(run).optString("error").equals(I18n.tr("server.kafka.streamExpired"))
                && WorkPart.notAvailableReason() != null && event(run).optString("error").contains(WorkPart.notAvailableReason())
                && run.responseHeaders.get("X-Frame-Options").size() == 1);
        check("the same id a second time: \"expired\"", event(sse("?job=" + job)).optString("error").equals(I18n.tr("server.kafka.streamExpired")));
        check("no CORS header: another site cannot read the stream", run.responseHeaders.getFirst("Access-Control-Allow-Origin") == null);
        FakeExchange post = FakeExchange.run(new KafkaEventStream(), new FakeExchange("POST", "/kafka_sse?job=" + job, "{}").withCookie());
        check("POST on the stream: refused", event(post).optBoolean("success", true) == false);

        OUT.println("\n== stream_start: at most a hundred waiting, none dropped ==");
        // Until 06/12/2026 the hundred-and-first emptied the list: every administrator's waiting operation was lost.
        JSONObject first = api(start, csrf).json();
        int taken = first.has("job") ? 1 : 0, status = 200;
        String refusal = "";
        for (int i = 0; i < 150 && status == 200; i++) {
            FakeExchange more = api(start, csrf);
            status = more.status;
            if (status == 200) taken++;
            else refusal = more.json().optString("error");
        }
        check("a hundred waiting, then 503 said (" + taken + " taken, then " + status + ")", taken == 100 && status == 503
                && I18n.tr("server.kafka.stream.tooMany").equals(refusal));
        FakeExchange waiting = sse("?job=" + first.optString("job"));
        check("  the first one waiting still opens (not dropped): " + event(waiting).optString("error"),
                waiting.status == 200 && !event(waiting).optString("error").equals(I18n.tr("server.kafka.streamExpired")));
        check("  and, one opened, there is room for one more", api(start, csrf).status == 200 && api(start, csrf).status == 503);

        OUT.println("\n== The Kafka page ==");
        // The page and its own script, a file of its own since the class split (CLASS-SPLIT.md, stage 2d).
        String page = PanelContent.getKafkaHtml();
        check("the page loads its script", page.contains(Assets.url("pages/kafka.js")));
        page += Assets.text("pages/kafka.js");
        check("every EventSource opens /kafka_sse?job=... and nothing else",
                page.contains("new EventSource('/kafka_sse?job=") && !page.matches("(?s).*new EventSource\\((?!'/kafka_sse\\?job=).*"));
        check("no password in a URL the page builds", !page.matches("(?s).*[?&](db)?[Pp]assword=.*"));

        OUT.println(failures == 0 ? "\nAll checks passed." : "\nFailed checks: " + failures);
        if (failures > 0) System.exit(1);
    }
}
