package org.daemoxcp.web.webserver;

import org.daemoxcp.web.system.FakeExchange;
import org.json.JSONObject;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * What of the work part's answer reaches the browser (security review 01/12/2026, F35). The work part is the less
 * trusted principal (ROOT-REDUCTION.md): if it were taken over, its answer went to the administrator's browser as it was,
 * and a text/html page of its own, framed into a panel page, ran its script in the panel's origin as the administrator.
 * Now the root part passes only what the work part's routes send, with the panel's security headers and a policy under
 * which nothing runs.
 *
 * <p>1. The rule (WorkChannel.answerHeaders), case by case. 2. Over a real Unix socket, a work part of the test answering
 * as a hostile one would, forwarded by WorkChannel.forward to a FakeExchange: a page refused with 502, a JSON answer
 * passed with the panel's headers over it and nothing of the work part's own. 3. In the sources: every route's own
 * headers are among those let through.
 *
 * Run it from the project's folder:
 *   java -cp tests:daemoxcp-web.jar org.daemoxcp.web.webserver.WorkAnswerTest
 */
public class WorkAnswerTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static List<String[]> h(String... kv) {
        List<String[]> l = new ArrayList<>();
        for (int i = 0; i + 1 < kv.length; i += 2) l.add(new String[]{kv[i], kv[i + 1]});
        return l;
    }

    static String names(List<String[]> l) {
        if (l == null) return "refused";
        StringBuilder b = new StringBuilder();
        for (String[] kv : l) b.append(b.length() == 0 ? "" : ", ").append(kv[0]).append(": ").append(kv[1]);
        return b.toString();
    }

    static boolean passes(int status, List<String[]> in) { return WorkChannel.answerHeaders(status, in) != null; }

    public static void main(String[] args) throws Exception {
        org.daemoxcp.web.i18n.I18n.setCurrent("en");
        rule();
        socket();
        sources();
        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static void rule() {
        System.out.println("\n== 1. The rule ==");
        check("JSON, 200: passes", passes(200, h("Content-Type", "application/json")));
        check("JSON with its charset, 400 and 500: pass", passes(400, h("Content-Type", "application/json; charset=UTF-8"))
                && passes(500, h("Content-Type", "application/json;charset=utf-8")));
        check("a stream of events with its own headers: passes, Connection and Cache-Control left to the panel: "
                        + names(WorkChannel.answerHeaders(200, h("Content-Type", "text/event-stream", "Cache-Control", "no-cache",
                        "Connection", "keep-alive", "X-Accel-Buffering", "no"))),
                names(WorkChannel.answerHeaders(200, h("Content-Type", "text/event-stream", "Cache-Control", "no-cache",
                        "Connection", "keep-alive", "X-Accel-Buffering", "no"))).equals("Content-Type: text/event-stream, X-Accel-Buffering: no"));
        check("a dump as an attachment, its name as SqlExportStart makes it: passes", passes(200, h("Content-Type", "application/octet-stream",
                "Content-Disposition", "attachment; filename=\"shop_db-05-12-2026-h-10-10am.sql\"")));
        check("  a database's name starting with _: passes", passes(200, h("Content-Type", "application/octet-stream",
                "Content-Disposition", "attachment; filename=\"_x-05-12-2026-h-10-10am.sql\"")));
        // A site's file (23/12/2026): every name the file manager's own header can hold, or no download of its passed.
        for (String name : List.of("index.php", ".htaccess", "a b.sql", "caff\u00e8 \"1\".pdf", "\u6587\u4ef6.zip", "a;b=c'd.txt", "\\back", "\u00e8".repeat(127), "\u6587".repeat(85),
                "x".repeat(255), "caff\uEFE8.txt", "-", "line\nend")) {
            String sent = org.daemoxcp.web.handlers.files.FilesApi.disposition(name);
            List<String[]> out = WorkChannel.answerHeaders(200, h("Content-Type", "application/octet-stream", "Content-Disposition", sent));
            check("a site's file downloaded: " + (sent.length() > 90 ? sent.substring(0, 90) + "..." : sent), out != null && out.get(1)[1].equals(sent));
        }
        check("no type: application/octet-stream given", names(WorkChannel.answerHeaders(405, h("Allow", "POST")))
                .equals("Allow: POST, Content-Type: application/octet-stream"));
        check("the redirect its routes make, to /index: passes", passes(302, h("Location", "/index")));
        for (Object[] c : new Object[][]{
                {"a page (text/html)", 200, h("Content-Type", "text/html; charset=utf-8")},
                {"a script (application/javascript)", 200, h("Content-Type", "application/javascript")},
                {"an SVG", 200, h("Content-Type", "image/svg+xml")},
                {"XML", 200, h("Content-Type", "text/xml")},
                {"two types, a page among them", 200, h("Content-Type", "application/json", "Content-Type", "text/html")},
                {"two types, each allowed on its own", 200, h("Content-Type", "application/json", "Content-Type", "application/octet-stream")},
                {"a download shown in the page (inline)", 200, h("Content-Type", "application/octet-stream", "Content-Disposition", "inline")},
                {"a file name with a quote", 200, h("Content-Disposition", "attachment; filename=\"a\\\".html\"")},
                {"two downloads", 200, h("Content-Disposition", "attachment; filename=\"a.sql\"", "Content-Disposition", "attachment; filename=\"b.sql\"")},
                {"something after a download's two names", 200, h("Content-Disposition", "attachment; filename=\"a.sql\"; filename*=UTF-8''a.sql; x=1")},
                {"a second name in another character set", 200, h("Content-Disposition", "attachment; filename=\"a.sql\"; filename*=UTF-7''a.sql")},
                {"a second name with a quote", 200, h("Content-Disposition", "attachment; filename=\"a.sql\"; filename*=UTF-8''a\".sql")},
                {"a second name longer than a name can be", 200, h("Content-Disposition", "attachment; filename=\"a.sql\"; filename*=UTF-8''" + "%C3".repeat(300))},
                {"a redirect elsewhere", 302, h("Location", "https://attacker.example/")},
                {"a redirect to another path of the panel", 302, h("Location", "/api/admins")},
                {"a redirect without a place", 302, h()},
                {"a Location on a 200", 200, h("Content-Type", "application/json", "Location", "/index")},
                {"a permanent redirect", 301, h("Location", "/index")},
                {"a status of the protocol (101)", 101, h()},
                {"a 304", 304, h()},
                {"a header split over two lines", 200, h("Content-Type", "application/json\r\nX-Evil: 1")},
                {"a header with a byte beyond ASCII", 200, h("X-Accel-Buffering", "nö")},
        }) {
            @SuppressWarnings("unchecked") List<String[]> in = (List<String[]>) c[2];
            check(c[0] + ": refused", !passes((int) c[1], in));
        }
        List<String[]> out = WorkChannel.answerHeaders(200, h("Content-Type", "application/json", "Set-Cookie", "__Host-x=1; Path=/",
                "Content-Security-Policy", "default-src *", "X-Frame-Options", "ALLOWALL", "Refresh", "0;url=https://attacker.example/",
                "Link", "<https://attacker.example/x.css>; rel=stylesheet", "Access-Control-Allow-Origin", "*", "Strict-Transport-Security", "max-age=0"));
        check("its own Set-Cookie, policy, framing, Refresh, Link, CORS, HSTS: dropped: " + names(out),
                names(out).equals("Content-Type: application/json"));
    }

    /** A work part of the test on a real socket, answering each connection with the next of {@code answers}. */
    static void socket() throws Exception {
        System.out.println("\n== 2. Forwarded over a real socket ==");
        Path dir = Files.createTempDirectory("work-answer-test-");
        Path sock = dir.resolve("work.sock");
        String me = System.getProperty("user.name");
        ServerSocketChannel server = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        server.bind(UnixDomainSocketAddress.of(sock));
        String page = "<!doctype html><script>parent.document.title='taken'</script>";
        Object[][] answers = {
                {200, h("Content-Type", "text/html; charset=utf-8", "Content-Security-Policy", "default-src *"), page},
                {200, h("Content-Type", "application/json", "Set-Cookie", "__Host-Web_Java=stolen; Path=/", "X-Frame-Options", "ALLOWALL",
                        "Content-Security-Policy", "default-src *"), "{\"success\":true}"},
        };
        Thread t = new Thread(() -> {
            for (Object[] a : answers) {
                try (SocketChannel c = server.accept()) {
                    InputStream in = Channels.newInputStream(c);
                    RootChannel.readRequest(in, WorkChannel.MAGIC);
                    byte[] body = ((String) a[2]).getBytes(StandardCharsets.UTF_8);
                    @SuppressWarnings("unchecked") List<String[]> hs = (List<String[]>) a[1];
                    OutputStream out = Channels.newOutputStream(c);
                    RootChannel.writeResponseHead(out, (int) a[0], body.length, hs);
                    out.write(body);
                    out.flush();
                } catch (Exception e) {
                    System.out.println("    (the test's work part: " + e + ")");
                }
            }
        }, "test-work-part");
        t.setDaemon(true);
        t.start();
        try {
            RootChannel.Request r = new RootChannel.Request("/get_mysql_user_db_list", "GET", "/get_mysql_user_db_list", null,
                    Map.of(), "203.0.113.9", "en", "", new byte[0]);
            FakeExchange hostile = new FakeExchange("GET", "/get_mysql_user_db_list", "");
            WorkChannel.forward(sock, me, r, null, null, hostile);
            check("a page of the work part's: refused with 502, a JSON error in its place: " + hostile.status + " " + hostile.text(),
                    hostile.status == 502 && hostile.json().optString("error").equals(org.daemoxcp.web.i18n.I18n.tr("server.work.badAnswer"))
                            && !hostile.text().contains("<script"));
            check("  with the panel's headers: " + hostile.responseHeaders.getFirst("X-Frame-Options"),
                    "DENY".equals(hostile.responseHeaders.getFirst("X-Frame-Options"))
                            && "nosniff".equals(hostile.responseHeaders.getFirst("X-Content-Type-Options")));

            FakeExchange json = new FakeExchange("GET", "/get_mysql_user_db_list", "");
            WorkChannel.forward(sock, me, r, null, null, json);
            check("a JSON answer: passed as it is, " + json.status + " " + json.text(),
                    json.status == 200 && new JSONObject(json.text()).optBoolean("success"));
            check("  without the work part's Set-Cookie", json.responseHeaders.get("Set-Cookie") == null);
            check("  the panel's framing rule, not the work part's: " + json.responseHeaders.get("X-Frame-Options"),
                    List.of("DENY").equals(json.responseHeaders.get("X-Frame-Options")));
            check("  a policy under which nothing runs, not the work part's: " + json.responseHeaders.get("Content-Security-Policy"),
                    List.of(WorkChannel.ANSWER_CSP).equals(json.responseHeaders.get("Content-Security-Policy"))
                            && WorkChannel.ANSWER_CSP.contains("sandbox") && WorkChannel.ANSWER_CSP.contains("default-src 'none'"));
            check("  nosniff and no-store", "nosniff".equals(json.responseHeaders.getFirst("X-Content-Type-Options"))
                    && "no-store".equals(json.responseHeaders.getFirst("Cache-Control")));
        } finally {
            server.close();
            Files.deleteIfExists(sock);
            Files.deleteIfExists(dir);
        }
    }

    static void sources() throws Exception {
        System.out.println("\n== 3. The work part's routes, in the sources ==");
        // Each work route's handler class, from Routes' own list, and its file.
        String routes = Files.readString(Path.of("src/main/java/org/daemoxcp/web/webserver/Routes.java"));
        java.util.Set<String> paths = new java.util.TreeSet<>(org.daemoxcp.web.system.WorkPart.ROUTES);
        paths.addAll(org.daemoxcp.web.system.WorkPart.SPLIT_ROUTES.keySet());
        paths.addAll(org.daemoxcp.web.system.WorkPart.STREAM_ROUTES);
        java.util.Map<String, Path> sources = new java.util.TreeMap<>();
        List<Path> all;
        try (var walk = Files.walk(Path.of("src/main/java"))) { all = walk.filter(x -> x.toString().endsWith(".java")).toList(); }
        List<String> unfound = new ArrayList<>();
        for (String route : paths) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("new Route\\(\"" + java.util.regex.Pattern.quote(route)
                    + "\",[^;]*?([A-Za-z0-9_]+)::new").matcher(routes);
            if (!m.find()) { unfound.add(route); continue; }
            String cls = m.group(1);
            java.util.regex.Pattern decl = java.util.regex.Pattern.compile("\\bclass " + cls + "\\b");
            Path f = null;
            for (Path x : all) if (decl.matcher(Files.readString(x)).find()) { f = x; break; }
            if (f == null) unfound.add(route + " (" + cls + ")"); else sources.put(cls, f);
        }
        check(paths.size() + " work routes, every handler found: " + sources.keySet(), unfound.isEmpty() && sources.size() >= 15);

        // Every header they set: a literal value, or a constant of the same file. Each must be let through as it is.
        // The routes answer through the pages' frame since PAGES-SHAPE.md (until 06/12/2026 each set its own
        // Content-Type, Cache-Control and Allow): the frame's file and the sites' helpers are read with them.
        java.util.regex.Pattern set = java.util.regex.Pattern.compile(
                "getResponseHeaders\\(\\)\\.(?:set|add)\\(\"([A-Za-z-]+)\", *(\"[^\"]*\"|[A-Z_]+)\\)");
        List<String> stopped = new ArrayList<>();
        int seen = 0;
        java.util.Map<String, Path> scanned = new java.util.TreeMap<>(sources);
        scanned.put("ExchangeHelpers", Path.of("src/main/java/org/daemoxcp/web/webserver/ExchangeHelpers.java"));
        scanned.put("SiteApi", Path.of("src/main/java/org/daemoxcp/web/handlers/vhost/SiteApi.java"));
        for (var e : scanned.entrySet()) {
            String text = Files.readString(e.getValue());
            java.util.regex.Matcher m = set.matcher(text);
            while (m.find()) {
                String name = m.group(1), value = m.group(2);
                if (!value.startsWith("\"")) {
                    java.util.regex.Matcher c = java.util.regex.Pattern.compile("static final String " + value + " *= *\"([^\"]*)\"").matcher(text);
                    if (!c.find()) { stopped.add(e.getKey() + " " + name + ": " + value + " (no constant)"); continue; }
                    value = c.group(1);
                } else value = value.substring(1, value.length() - 1);
                seen++;
                boolean location = name.equalsIgnoreCase("Location");
                List<String[]> out = WorkChannel.answerHeaders(location ? 302 : 200, h(name, value));
                boolean panelsOwn = List.of("cache-control", "connection").contains(name.toLowerCase(java.util.Locale.ROOT));
                final String n = name, v = value;
                boolean through = out != null && out.stream().anyMatch(kv -> kv[0].equalsIgnoreCase(n) && kv[1].equals(v));
                if (!(through || (out != null && panelsOwn))) stopped.add(e.getKey() + " " + name + ": " + value);
            }
        }
        check(seen + " headers the routes and their frame set, every one let through (Cache-Control and Connection set by the panel)"
                + (stopped.isEmpty() ? "" : ": " + stopped), seen >= 7 && stopped.isEmpty());
        // The frame's Allow on another method (its value the route's methods, no literal to read): let through on a 405.
        List<String[]> allow = WorkChannel.answerHeaders(405, h("Allow", "GET, POST"));
        check("  the frame's Allow on a 405 let through as it is", allow != null
                && allow.stream().anyMatch(kv -> kv[0].equalsIgnoreCase("Allow") && kv[1].equals("GET, POST")));
    }
}
