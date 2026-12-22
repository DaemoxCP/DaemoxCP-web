package org.daemoxcp.web.handlers.cloudflare;

import com.sun.net.httpserver.HttpServer;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.cloudflare.CloudflareManager;
import org.daemoxcp.web.db.DatabaseManager;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.FakeExchange;
import org.daemoxcp.web.webserver.WebSessions;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The Cloudflare accounts' page in the pages' shape (PAGES-SHAPE.md): GET and POST /cloudflare_api, the real handler
 * with a Cloudflare of the test's own (CloudflareApi.cloudflare, an HTTP server on 127.0.0.1 that answers
 * /user/tokens/verify as Cloudflare does, by the token it is given), on this run's own database.
 *
 * <p>Until 06/12/2026 the token came in the body, every value was trimmed and any text taken, another method was
 * refused in English without Allow, a token Cloudflare refused was answered 200, a database error's text reached the
 * page, and no change wrote a line.
 *
 * <p>Run it from the folder with src/, with a "database/" directory there (the SQLite path is relative); it reaches no
 * real Cloudflare and changes nothing outside its folder.
 */
public class CloudflareApiTest {

    private static int failures = 0;
    static final PrintStream OUT = System.out;

    static void check(String what, boolean ok) {
        OUT.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failures++;
    }

    // Tokens as Cloudflare gives them (letters, digits, _ and -), each answered by the test's Cloudflare its own way.
    static final String GOOD = "kcatGood_0123456789abcdefghijklmnopqrstuv";
    static final String GOOD2 = "kcatSecond-0123456789abcdefghijklmnopqrstu";
    static final String OFF = "kcatDisabled0123456789abcdefghijklmnopqrs";
    static final String BAD = "kcatRefused0123456789abcdefghijklmnopqrst";
    static final String WORDY = "kcatWordy0123456789abcdefghijklmnopqrstuv";
    /** The tokens Cloudflare was asked about, in order. */
    static final List<String> asked = new ArrayList<>();
    static String csrf;

    public static void main(String[] args) throws Exception {
        I18n.setCurrent("en");
        HttpServer cf = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        cf.createContext("/user/tokens/verify", ex -> {
            String token = String.valueOf(ex.getRequestHeaders().getFirst("Authorization")).replaceFirst("^Bearer ", "");
            synchronized (asked) { asked.add(token); }
            JSONObject answer = switch (token) {
                case GOOD, GOOD2 -> new JSONObject().put("success", true).put("result", new JSONObject().put("status", "active"));
                case OFF -> new JSONObject().put("success", true).put("result", new JSONObject().put("status", "disabled"));
                case WORDY -> new JSONObject().put("success", false).put("errors", new JSONArray().put(new JSONObject().put("code", 1000)
                        .put("message", "Invalid è token\n" + "x".repeat(300))));
                default -> new JSONObject().put("success", false).put("errors", new JSONArray().put(new JSONObject().put("code", 1000)
                        .put("message", "Invalid API Token")));
            };
            byte[] b = answer.toString().getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(answer.optBoolean("success") ? 200 : 400, b.length);
            try (OutputStream o = ex.getResponseBody()) { o.write(b); }
        });
        cf.start();
        CloudflareManager keep = CloudflareApi.cloudflare;
        CloudflareApi.cloudflare = new CloudflareManager("http://127.0.0.1:" + cf.getAddress().getPort());
        try {
            csrf = bench();
            frame();
            test();
            add();
            update();
            delete();
            page();
            notRead();
        } catch (Throwable t) {
            check("the run reached its end (" + t.getClass().getSimpleName() + ": " + t.getMessage() + ")", false);
            t.printStackTrace(OUT);
        } finally {
            CloudflareApi.cloudflare = keep;
            cf.stop(0);
        }
        OUT.println(failures == 0 ? "\nALL GREEN" : "\n" + failures + " CHECKS FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    static String bench() throws Exception {
        PrintStream out = System.out;
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        Main.dbManager = new DatabaseManager();
        if (Main.dbManager.check_tables() < 2) { Main.dbManager.create_tables(); Main.dbManager.insert_data_default(); }
        // The work part's database: the one that holds the accounts.
        Main.dbManager.ownsCloudflare = true;
        Main.dbManager.ensureCloudflareTable();
        Main.sessionsManager = new WebSessions();
        String sid = (String) Main.sessionsManager.Add_Session(FakeExchange.UA, FakeExchange.IP)[1];
        Main.sessionsManager.setUsername(sid, "admin");
        String prefix;
        try (var rs = Main.dbManager.get_data_config()) { rs.next(); prefix = rs.getString("panel_sessions_prefix"); }
        System.setOut(out);
        FakeExchange.cookie = prefix + "=" + sid;
        FakeExchange.auditTable();
        // This run's own database: what an earlier run left of the page goes first.
        sql("DELETE FROM cf_accounts");
        sql("DELETE FROM audit_log WHERE action LIKE 'CLOUDFLARE_ACCOUNT_%'");
        return Main.sessionsManager.getCsrfToken(sid);
    }

    static String tr(String key) { return I18n.tr(key); }

    static FakeExchange post(String body, String token) throws Exception {
        FakeExchange ex = new FakeExchange("POST", "/cloudflare_api", body).withCookie();
        return FakeExchange.run(new CloudflareApi(), token == null ? ex : ex.withToken(token));
    }

    static FakeExchange act(Object... kv) throws Exception {
        JSONObject b = new JSONObject();
        for (int i = 0; i < kv.length; i += 2) b.put((String) kv[i], kv[i + 1]);
        return post(b.toString(), csrf);
    }

    static FakeExchange list() throws Exception {
        return FakeExchange.run(new CloudflareApi(), new FakeExchange("GET", "/cloudflare_api", null).withCookie());
    }

    static JSONArray accounts() throws Exception {
        FakeExchange g = list();
        return g.status == 200 ? g.json().optJSONArray("accounts") : null;
    }

    /** A refusal in the pages' shape: the status, {"success": false, "error": text} and nothing else. */
    static boolean refused(FakeExchange s, int status, String text) {
        JSONObject j;
        try { j = s.json(); } catch (Exception e) { return false; }
        return s.status == status && j.length() == 2 && !j.optBoolean("success", true) && text.equals(j.optString("error"))
                && "application/json; charset=utf-8".equals(s.responseHeaders.getFirst("Content-Type"))
                && "no-store".equals(s.responseHeaders.getFirst("Cache-Control"));
    }

    static int rows() throws Exception {
        try (var st = Main.dbManager.get_connection().createStatement(); var rs = st.executeQuery("SELECT COUNT(*) FROM cf_accounts")) {
            return rs.getInt(1);
        }
    }

    /** The account's row as stored: label, email, the token as written in the table. */
    static String[] row(int id) throws Exception {
        try (var ps = Main.dbManager.get_connection().prepareStatement("SELECT label, email, api_token FROM cf_accounts WHERE id = ?")) {
            ps.setInt(1, id);
            try (var rs = ps.executeQuery()) {
                return rs.next() ? new String[] { rs.getString(1), rs.getString(2), rs.getString(3) } : null;
            }
        }
    }

    static void sql(String statement) throws Exception {
        try (var st = Main.dbManager.get_connection().createStatement()) { st.executeUpdate(statement); }
    }

    static int lines() throws Exception {
        return FakeExchange.audit("CLOUDFLARE_ACCOUNT_ADDED").size() + FakeExchange.audit("CLOUDFLARE_ACCOUNT_CHANGED").size()
                + FakeExchange.audit("CLOUDFLARE_ACCOUNT_DELETED").size();
    }

    static String last(String action) throws Exception {
        List<String> all = FakeExchange.audit(action);
        return all.isEmpty() ? "" : all.getLast();
    }

    // ===================== the frame =====================

    static void frame() throws Exception {
        OUT.println("== the frame ==");
        FakeExchange g = list();
        check("GET, no account yet: 200 {success: true, accounts: []}", g.status == 200
                && g.json().similar(new JSONObject().put("success", true).put("accounts", new JSONArray()))
                && "application/json; charset=utf-8".equals(g.responseHeaders.getFirst("Content-Type")));
        String add = new JSONObject().put("action", "add").put("label", "Main").put("token", GOOD).toString();
        asked.clear();
        check("POST without the token in the header: 403, nothing added, Cloudflare never asked",
                refused(post(add, null), 403, tr("server.common.invalidToken")) && rows() == 0 && asked.isEmpty());
        check("  the token in the body only (as until 06/12/2026): 403",
                refused(post(new JSONObject(add).put("csrf_token", csrf).toString(), null), 403, tr("server.common.invalidToken")) && rows() == 0);
        check("  another session's token: 403", refused(post(add, "0".repeat(64)), 403, tr("server.common.invalidToken")) && rows() == 0);
        check("a body beyond its bound (4096 bytes): 413, nothing added, Cloudflare never asked",
                refused(post(new JSONObject(add).put("pad", "x".repeat(4096)).toString(), csrf), 413, tr("server.common.tooLarge"))
                        && rows() == 0 && asked.isEmpty());
        check("not JSON, a JSON array: 400", refused(post("action=add", csrf), 400, tr("server.common.badRequest"))
                && refused(post("[]", csrf), 400, tr("server.common.badRequest")));
        for (Object a : new Object[] { "", "ADD", " add", "list", 1, JSONObject.NULL })
            check("  the action " + JSONObject.valueToString(a) + ": 400, said", refused(act("action", a, "label", "Main", "token", GOOD), 400,
                    tr("server.cf.badAction")) && rows() == 0);
        check("  no action: 400", refused(post(new JSONObject().put("label", "Main").toString(), csrf), 400, tr("server.cf.badAction")));
        FakeExchange put = FakeExchange.run(new CloudflareApi(), new FakeExchange("PUT", "/cloudflare_api", add).withCookie().withToken(csrf));
        check("another method: 405 with Allow: GET, POST, in the panel's language",
                refused(put, 405, tr("server.common.methodNotAllowed")) && "GET, POST".equals(put.responseHeaders.getFirst("Allow")) && rows() == 0);
        FakeExchange none = FakeExchange.run(new CloudflareApi(), new FakeExchange("GET", "/cloudflare_api", null));
        check("without a session: 401", refused(none, 401, tr("server.common.unauthorized")));
        FakeExchange host = new FakeExchange("GET", "/cloudflare_api", null).withCookie();
        host.requestHeaders.set("Host", "evil.example:2096");
        FakeExchange.run(new CloudflareApi(), host);
        check("another Host: closed with no answer", host.closed && host.status == -1);
        check("Cloudflare never asked by any of these, no line written", asked.isEmpty() && lines() == 0);
    }

    // ===================== test =====================

    static final Object[] NOT_TOKENS = { "", " " + GOOD, GOOD + " ", GOOD + "\n", "x".repeat(19), "x".repeat(201),
            GOOD.substring(0, 20) + "+" + GOOD.substring(21), GOOD.substring(0, 20) + "è" + GOOD.substring(21), 12345, JSONObject.NULL };

    static void test() throws Exception {
        OUT.println("== test ==");
        asked.clear();
        for (Object t : NOT_TOKENS)
            check("  the token " + shown(t) + ": 400, said, Cloudflare never asked",
                    refused(act("action", "test", "token", t), 400, tr("server.cf.badToken")) && asked.isEmpty());
        check("  no token: 400", refused(act("action", "test"), 400, tr("server.cf.badToken")) && asked.isEmpty());
        check("  20 and 200 characters: asked as they are", act("action", "test", "token", "x".repeat(20)).status == 200
                && act("action", "test", "token", "x".repeat(200)).status == 200 && asked.equals(List.of("x".repeat(20), "x".repeat(200))));
        asked.clear();
        FakeExchange ok = act("action", "test", "token", GOOD);
        check("a token Cloudflare takes: 200, valid, its sentence; asked once as typed", ok.status == 200
                && ok.json().similar(new JSONObject().put("success", true).put("valid", true).put("message", tr("server.cfw.tokenOk")))
                && asked.equals(List.of(GOOD)));
        FakeExchange off = act("action", "test", "token", OFF);
        check("a token disabled at Cloudflare: 200, not valid, its status said in the panel's language (" + off.text() + ")",
                off.status == 200 && !off.json().optBoolean("valid", true)
                        && off.json().optString("message").equals(I18n.tr("server.cfw.tokenStatus", Map.of("status", "disabled"))));
        FakeExchange bad = act("action", "test", "token", BAD);
        check("a token Cloudflare refuses: 200, not valid, Cloudflare's words", bad.status == 200 && !bad.json().optBoolean("valid", true)
                && bad.json().optString("message").equals("Invalid API Token"));
        FakeExchange wordy = act("action", "test", "token", WORDY);
        String w = wordy.json().optString("message");
        check("  Cloudflare's words made printable and short: 200 at most, other characters as ? (" + w.length() + ")",
                w.startsWith("Invalid ? token?x") && w.length() == 203 && w.endsWith("...") && w.chars().allMatch(c -> c >= 0x20 && c <= 0x7E));
        CloudflareManager keep = CloudflareApi.cloudflare;
        FakeExchange down;
        try (var closed = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            CloudflareApi.cloudflare = new CloudflareManager("http://127.0.0.1:" + closed.getLocalPort());
            closed.close();
            down = act("action", "test", "token", GOOD);
        } finally {
            CloudflareApi.cloudflare = keep;
        }
        String d = down.json().optString("message");
        check("Cloudflare not answering: 200, not valid, said in printable words (" + d + ")", down.status == 200
                && !down.json().optBoolean("valid", true) && !d.isEmpty() && d.chars().allMatch(c -> c >= 0x20 && c <= 0x7E));
        check("a test writes no line", lines() == 0);
    }

    static String shown(Object t) {
        String s = JSONObject.valueToString(t);
        return s.length() > 40 ? s.substring(0, 37) + "...\"" : s;
    }

    // ===================== add =====================

    static int mainId;

    static void add() throws Exception {
        OUT.println("== add ==");
        asked.clear();
        Object[] notLabels = { "", " Main", "Main ", "Main  shop", "-Main", "Mèin", "Main\tshop", "x".repeat(61), 7, JSONObject.NULL };
        for (Object l : notLabels)
            check("  the label " + shown(l) + ": 400, said, nothing added, Cloudflare never asked",
                    refused(act("action", "add", "label", l, "token", GOOD), 400, tr("server.cf.badLabel")) && rows() == 0 && asked.isEmpty());
        check("  no label: 400", refused(act("action", "add", "token", GOOD), 400, tr("server.cf.badLabel")) && rows() == 0);
        Object[] notEmails = { "x", "a@b", " a@b.co", "a@b.co ", "a@b..co", "a@-b.co", "a b@c.co", "è@b.co", "a@" + "b".repeat(250) + ".co", 5,
                JSONObject.NULL };
        for (Object e : notEmails)
            check("  the e-mail address " + shown(e) + ": 400, said, nothing added",
                    refused(act("action", "add", "label", "Main", "email", e, "token", GOOD), 400, tr("server.cf.badEmail")) && rows() == 0 && asked.isEmpty());
        for (Object t : NOT_TOKENS)
            check("  the token " + shown(t) + ": 400, said, nothing added",
                    refused(act("action", "add", "label", "Main", "token", t), 400, tr("server.cf.badToken")) && rows() == 0 && asked.isEmpty());
        check("  no token: 400", refused(act("action", "add", "label", "Main"), 400, tr("server.cf.badToken")) && rows() == 0);
        check("  a token Cloudflare refuses: 400 with Cloudflare's words, nothing added, no line",
                refused(act("action", "add", "label", "Main", "token", BAD), 400, I18n.tr("server.cf.tokenRefused", Map.of("message", "Invalid API Token")))
                        && rows() == 0 && lines() == 0 && asked.equals(List.of(BAD)));
        check("  a token disabled at Cloudflare: 400, its status said", refused(act("action", "add", "label", "Main", "token", OFF), 400,
                I18n.tr("server.cf.tokenRefused", Map.of("message", I18n.tr("server.cfw.tokenStatus", Map.of("status", "disabled"))))) && rows() == 0);

        // The storage refusing (a trigger on this run's own table): said, nothing of the database's words, no line.
        sql("CREATE TRIGGER kcat_no_insert BEFORE INSERT ON cf_accounts BEGIN SELECT RAISE(ABORT, 'kcat refused /var/db/secret'); END");
        FakeExchange stored;
        try {
            stored = act("action", "add", "label", "Main", "token", GOOD);
        } finally {
            sql("DROP TRIGGER IF EXISTS kcat_no_insert");
        }
        check("the storage refusing: 500, said, never the database's words, nothing added, no line",
                refused(stored, 500, tr("server.cf.saveError")) && !stored.text().contains("kcat refused") && rows() == 0 && lines() == 0);

        asked.clear();
        FakeExchange made = act("action", "add", "label", "Main shop.it", "email", "ops@example.org", "token", GOOD);
        mainId = made.status == 200 ? made.json().optInt("account_id") : 0;
        check("added: 200, said, its number; the token asked of Cloudflare once", made.status == 200 && made.json().optBoolean("success")
                && made.json().optString("message").equals(tr("server.cf.added")) && mainId > 0 && asked.equals(List.of(GOOD)));
        String[] r = row(mainId);
        check("  stored as given, the token encrypted (never as typed)", r != null && r[0].equals("Main shop.it") && r[1].equals("ops@example.org")
                && r[2].startsWith("v1:") && !r[2].contains(GOOD));
        check("  its line: who, its number and label, never the token (" + last("CLOUDFLARE_ACCOUNT_ADDED") + ")",
                last("CLOUDFLARE_ACCOUNT_ADDED").equals("admin|id=" + mainId + " label=Main shop.it|" + FakeExchange.IP));
        JSONArray all = accounts();
        JSONObject listed = all == null || all.length() != 1 ? null : all.getJSONObject(0);
        check("  listed: its label and address, the token masked, never whole", listed != null && listed.optInt("id") == mainId
                && listed.optString("label").equals("Main shop.it") && listed.optString("email").equals("ops@example.org")
                && listed.optString("token_masked").equals(CloudflareManager.maskToken(GOOD)) && !list().text().contains(GOOD));
        FakeExchange edges = act("action", "add", "label", "x".repeat(60), "email", "", "token", "x".repeat(200));
        check("  60 characters of label, an empty address and 200 of token: taken (Cloudflare refuses that token: 400)", refused(edges, 400,
                I18n.tr("server.cf.tokenRefused", Map.of("message", "Invalid API Token"))));
        FakeExchange one = act("action", "add", "label", "Z", "token", GOOD2);
        int oneId = one.status == 200 ? one.json().optInt("account_id") : 0;
        check("  one character of label, no address at all: added", oneId > 0 && row(oneId) != null && row(oneId)[1].isEmpty());
        act("action", "delete", "account_id", oneId);
    }

    // ===================== update =====================

    static void update() throws Exception {
        OUT.println("== update ==");
        for (Object id : new Object[] { "" + mainId, 0, -1, 1.5, JSONObject.NULL, Long.MAX_VALUE })
            check("  the account " + shown(id) + ": 400, said", refused(act("action", "update", "account_id", id, "label", "Other"), 400,
                    tr("server.cf.badId")));
        check("  no account: 400", refused(act("action", "update", "label", "Other"), 400, tr("server.cf.badId")));
        check("  one that is not there: 404", refused(act("action", "update", "account_id", 99999, "label", "Other"), 404, tr("server.cf.notFound")));
        String[] before = row(mainId);
        check("  a label not one: 400, nothing changed", refused(act("action", "update", "account_id", mainId, "label", "Other "), 400,
                tr("server.cf.badLabel")) && java.util.Arrays.equals(row(mainId), before));
        check("  an address not one: 400, nothing changed", refused(act("action", "update", "account_id", mainId, "label", "Main", "email", "a@b"), 400,
                tr("server.cf.badEmail")) && java.util.Arrays.equals(row(mainId), before));
        asked.clear();
        for (Object t : new Object[] { " " + GOOD, "x".repeat(19), 5, JSONObject.NULL })
            check("  a new token " + shown(t) + " not one: 400, nothing changed, Cloudflare never asked",
                    refused(act("action", "update", "account_id", mainId, "label", "Main", "token", t), 400, tr("server.cf.badToken"))
                            && java.util.Arrays.equals(row(mainId), before) && asked.isEmpty());
        check("  a new token Cloudflare refuses: 400, nothing changed", refused(act("action", "update", "account_id", mainId, "label", "Main",
                "token", BAD), 400, I18n.tr("server.cf.tokenRefused", Map.of("message", "Invalid API Token"))) && java.util.Arrays.equals(row(mainId), before));
        check("no change written by any of these", FakeExchange.audit("CLOUDFLARE_ACCOUNT_CHANGED").isEmpty());

        asked.clear();
        FakeExchange relabel = act("action", "update", "account_id", mainId, "label", "Shop", "email", "dns@example.org");
        String[] after = row(mainId);
        check("label and address changed, no token sent: 200, said, the token kept as it was, Cloudflare not asked", relabel.status == 200
                && relabel.json().similar(new JSONObject().put("success", true).put("message", tr("server.cf.changed")))
                && after[0].equals("Shop") && after[1].equals("dns@example.org") && after[2].equals(before[2]) && asked.isEmpty());
        check("  its line: the label before and after, the address changed, nothing of the token (" + last("CLOUDFLARE_ACCOUNT_CHANGED") + ")",
                last("CLOUDFLARE_ACCOUNT_CHANGED").equals("admin|id=" + mainId + " label=Main shop.it -> Shop email changed|" + FakeExchange.IP));
        FakeExchange empty = act("action", "update", "account_id", mainId, "label", "Shop", "email", "dns@example.org", "token", "");
        check("  an empty token: kept, the line says nothing changed but the request", empty.status == 200 && row(mainId)[2].equals(before[2])
                && last("CLOUDFLARE_ACCOUNT_CHANGED").equals("admin|id=" + mainId + " label=Shop|" + FakeExchange.IP));
        FakeExchange retoken = act("action", "update", "account_id", mainId, "label", "Shop", "email", "dns@example.org", "token", GOOD2);
        check("  a new token Cloudflare takes: 200, stored encrypted, masked as the new one, its line says so", retoken.status == 200
                && !row(mainId)[2].equals(before[2]) && row(mainId)[2].startsWith("v1:")
                && accounts().getJSONObject(0).optString("token_masked").equals(CloudflareManager.maskToken(GOOD2))
                && last("CLOUDFLARE_ACCOUNT_CHANGED").equals("admin|id=" + mainId + " label=Shop token changed|" + FakeExchange.IP)
                && asked.equals(List.of(GOOD2)));
        FakeExchange noEmail = act("action", "update", "account_id", mainId, "label", "Shop");
        check("  no address sent: the address emptied, said in the line", noEmail.status == 200 && row(mainId)[1].isEmpty()
                && last("CLOUDFLARE_ACCOUNT_CHANGED").equals("admin|id=" + mainId + " label=Shop email changed|" + FakeExchange.IP));

        int changed = FakeExchange.audit("CLOUDFLARE_ACCOUNT_CHANGED").size();
        String[] kept = row(mainId);
        sql("CREATE TRIGGER kcat_no_update BEFORE UPDATE ON cf_accounts BEGIN SELECT RAISE(ABORT, 'kcat refused'); END");
        FakeExchange refusedStore;
        try {
            refusedStore = act("action", "update", "account_id", mainId, "label", "Refused");
        } finally {
            sql("DROP TRIGGER IF EXISTS kcat_no_update");
        }
        check("the storage refusing a change: 500, said, nothing changed, no line", refused(refusedStore, 500, tr("server.cf.saveError"))
                && java.util.Arrays.equals(row(mainId), kept) && FakeExchange.audit("CLOUDFLARE_ACCOUNT_CHANGED").size() == changed);
    }

    // ===================== delete =====================

    static void delete() throws Exception {
        OUT.println("== delete ==");
        for (Object id : new Object[] { "" + mainId, 0, -1, 1.5, JSONObject.NULL })
            check("  the account " + shown(id) + ": 400, said, still there", refused(act("action", "delete", "account_id", id), 400,
                    tr("server.cf.badId")) && row(mainId) != null);
        check("  one that is not there: 404", refused(act("action", "delete", "account_id", 99999), 404, tr("server.cf.notFound")));
        int deleted = FakeExchange.audit("CLOUDFLARE_ACCOUNT_DELETED").size();
        sql("CREATE TRIGGER kcat_no_delete BEFORE DELETE ON cf_accounts BEGIN SELECT RAISE(ABORT, 'kcat refused'); END");
        FakeExchange refusedStore;
        try {
            refusedStore = act("action", "delete", "account_id", mainId);
        } finally {
            sql("DROP TRIGGER IF EXISTS kcat_no_delete");
        }
        check("the storage refusing a deletion: 500, said, still there, no line of it", refused(refusedStore, 500, tr("server.cf.deleteError"))
                && row(mainId) != null && FakeExchange.audit("CLOUDFLARE_ACCOUNT_DELETED").size() == deleted);
        FakeExchange gone = act("action", "delete", "account_id", mainId);
        check("deleted: 200, said, gone, its line with its label", gone.status == 200
                && gone.json().similar(new JSONObject().put("success", true).put("message", tr("server.cf.deleted"))) && row(mainId) == null
                && last("CLOUDFLARE_ACCOUNT_DELETED").equals("admin|id=" + mainId + " label=Shop|" + FakeExchange.IP));
        check("  deleted again: 404", refused(act("action", "delete", "account_id", mainId), 404, tr("server.cf.notFound")));
        check("  the list empty again", accounts() != null && accounts().isEmpty());
    }

    // ===================== the page, the route, the lines =====================

    static String attribute(String html, String id, String name) {
        Matcher m = Pattern.compile("<input[^>]*\\bid=\"" + id + "\"[^>]*>", Pattern.DOTALL).matcher(html);
        if (!m.find()) return null;
        Matcher a = Pattern.compile("\\b" + name + "=\"([^\"]*)\"").matcher(m.group());
        return a.find() ? a.group(1) : null;
    }

    /**
     * The accounts' table not read (MAIL-PARITY.md stage 6, from DaemoxCP Mail's pull request 354): until 18/12/2026 that
     * was "no account", on this page, in a site's deletion (no DNS record proposed) and for a certificate.
     */
    static void notRead() throws Exception {
        OUT.println("== the accounts' table not read ==");
        // A table that cannot be read: the panel makes a missing one again and adds missing columns, never an id.
        sql("ALTER TABLE cf_accounts RENAME TO cf_accounts_aside");
        sql("CREATE TABLE cf_accounts (broken TEXT)");
        try {
            boolean refusedRead;
            try { Main.dbManager.listCloudflareAccounts(); refusedRead = false; } catch (IllegalStateException e) { refusedRead = true; }
            check("the table not read: listCloudflareAccounts refuses, never an empty list", refusedRead);
            FakeExchange g = list();
            JSONObject j;
            try { j = g.json(); } catch (Exception e) { j = new JSONObject(); }
            check("  the page's list: refused (" + g.status + " " + j + "), never {accounts: []}", g.status == 500
                    && !j.has("accounts") && !j.optBoolean("success", true));
        } finally {
            sql("DROP TABLE cf_accounts");
            sql("ALTER TABLE cf_accounts_aside RENAME TO cf_accounts");
        }
        check("  the table back: the list read again", accounts() != null);
    }

    static void page() throws Exception {
        OUT.println("== the page, the route, the lines ==");
        // The page as the panel sends it: the address's field from rule r4's profile email (InputProfiles).
        String html = org.daemoxcp.web.security.InputProfiles.expand(Files.readString(Path.of("src/main/resources/pages/cloudflare.html")));
        check("the fields' rules are the server's: the same patterns and lengths",
                CloudflareApi.LABEL.pattern().equals(attribute(html, "cfLabel", "pattern")) && "60".equals(attribute(html, "cfLabel", "maxlength"))
                        && org.daemoxcp.web.security.InputProfiles.EMAIL.pattern().equals(attribute(html, "cfEmail", "pattern"))
                        && "254".equals(attribute(html, "cfEmail", "maxlength")) && "off".equals(attribute(html, "cfEmail", "autocomplete"))
                        && CloudflareApi.TOKEN.pattern().equals(attribute(html, "cfToken", "pattern")) && "200".equals(attribute(html, "cfToken", "maxlength")));
        check("  every field has its label and its help", html.contains("<label class=\"form-label\" for=\"cfLabel\">")
                && html.contains("<label class=\"form-label\" for=\"cfEmail\">") && html.contains("<label class=\"form-label\" for=\"cfToken\">")
                && "cfLabelHelp".equals(attribute(html, "cfLabel", "aria-describedby")) && "cfEmailHelp".equals(attribute(html, "cfEmail", "aria-describedby")));
        String routes = Files.readString(Path.of("src/main/java/org/daemoxcp/web/webserver/Routes.java"));
        check("the route: sites.view to read and test, sites.manage and a recent confirmation to change", routes.contains(
                "new Route(\"/cloudflare_api\", Access.api(SITES_VIEW, SITES_MANAGE).reading(\"test\").confirmingChanges(), CloudflareApi::new)"));
        var f = org.daemoxcp.web.system.WorkOps.class.getDeclaredField("AUDIT_LINES");
        f.setAccessible(true);
        @SuppressWarnings("unchecked") Map<String, java.util.Set<String>> lines = (Map<String, java.util.Set<String>>) f.get(null);
        check("the work part may write the page's three lines, and only for its route", java.util.Set.of("CLOUDFLARE_ACCOUNT_ADDED",
                "CLOUDFLARE_ACCOUNT_CHANGED", "CLOUDFLARE_ACCOUNT_DELETED").equals(lines.get("/cloudflare_api")));
        String js = Files.readString(Path.of("src/main/resources/assets/pages/cloudflare.js"));
        check("the page's script: the token in the header (panelPost), each answer read by panelAnswer, nothing trimmed",
                js.contains("panelPost('/cloudflare_api'") && !js.contains("csrf_token") && !js.contains(".trim()") && !js.contains("r.json()"));
    }
}
