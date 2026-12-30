package org.daemoxcp.web.webserver;

import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.system.FakeExchange;
import org.json.JSONObject;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Every route answers only at its own path (SSLWebServer.onlyItsPath, MAIL-PARITY.md stage 3). HttpServer gives a route
 * every path that begins with it: until 18/12/2026 "/statsx" and "/stats/x" answered as "/stats", and "/" took every path
 * the panel does not have ("/robots.txt", "/.git/config", "/api/no-such-route") and answered with the sign-in page.
 *
 * <ol>
 *   <li>Every route of Routes.all(), through onlyItsPath as the server wraps it: served at its own path (with a query
 *       too), 404 at its path plus "x", "/", "/x", and at its path with a letter written as %XX; the handler never runs
 *       for those. The folders of files (staticAsset) still get the longer paths.</li>
 *   <li>The 404: JSON with the text under /api/ and for an API's route, the not-found page elsewhere, in English and in
 *       Italian (cookie, then the browser's language), with its title, one h1, the link to "/", the strict policy, never
 *       kept; "/" gives it for "/robots.txt", "/.git/config", "//home", "/index/x".</li>
 *   <li>The web part's forwarding: a path that is not the route's gets 404 before anything is forwarded.</li>
 *   <li>The sources: the server wraps every route it answers itself in onlyItsPath, the root part takes only the exact
 *       path (SeparationTest sends it the wrong ones), and every address the pages and their scripts use is a route.</li>
 * </ol>
 *
 * No network, no root: the requests are FakeExchange. Run on the VM (the Mac only builds):
 *   java -cp "classes:daemoxcp-web.jar" org.daemoxcp.web.webserver.ExactRoutesTest
 * Created by Pietro Giuseppe D'Amico.
 */
public class ExactRoutesTest {

    private static int failed = 0;

    private static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    /** A handler that only says it ran. */
    private static final class Marker implements HttpHandler {
        int runs = 0;

        @Override
        public void handle(com.sun.net.httpserver.HttpExchange exchange) throws java.io.IOException {
            runs++;
            exchange.sendResponseHeaders(204, -1);
        }
    }

    private static FakeExchange ask(HttpHandler h, String uri) throws Exception {
        return ask(h, uri, null);
    }

    private static FakeExchange ask(HttpHandler h, String uri, String acceptLanguage) throws Exception {
        FakeExchange e = new FakeExchange("GET", uri, null);
        if (acceptLanguage != null) e.requestHeaders.set("Accept-Language", acceptLanguage);
        // Not FakeExchange.run: that opens a work token for a work route, and these handlers are markers.
        h.handle(e);
        return e;
    }

    public static void main(String[] args) throws Exception {
        String en = new String(ExactRoutesTest.class.getResourceAsStream("/lang/en.json").readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        String it = new String(ExactRoutesTest.class.getResourceAsStream("/lang/it.json").readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        JSONObject EN = new JSONObject(en), IT = new JSONObject(it);

        System.out.println("== 1. Every route at its own path only ==");
        List<Routes.Route> all = Routes.all();
        int exact = 0, folders = 0;
        List<String> wrong = new ArrayList<>();
        for (Routes.Route r : all) {
            Marker m = new Marker();
            HttpHandler h = SSLWebServer.onlyItsPath(r.path(), r.access(), m);
            if (SSLWebServer.staticAsset(r.path())) {
                FakeExchange file = ask(h, r.path() + "x.js");
                if (m.runs != 1 || file.status != 204) wrong.add(r.path() + " (a folder of files, its file not served)");
                folders++;
                continue;
            }
            FakeExchange own = ask(h, r.path());
            FakeExchange query = ask(h, r.path() + "?a=1&b=" + "%2F");
            if (own.status != 204 || query.status != 204 || m.runs != 2) wrong.add(r.path() + " (not served at its own path)");
            int before = m.runs;
            for (String other : List.of(r.path() + "x", r.path() + "/", r.path() + "/x", r.path() + "/x/y", r.path() + "%2Fx")) {
                if (other.startsWith("//")) continue;
                FakeExchange e = ask(h, other);
                if (e.status != 404) wrong.add(other + " (" + e.status + ")");
            }
            // A letter written as %XX: the same path decoded, not the same as sent.
            String encoded = encodeOneLetter(r.path());
            if (encoded != null && ask(h, encoded).status != 404) wrong.add(encoded + " (served)");
            if (m.runs != before) wrong.add(r.path() + " (its handler ran for another path)");
            exact++;
        }
        check(exact + " routes served at their own path and with a query; their path plus x, /, /x, /x/y, %2Fx and a letter "
                + "as %XX: 404, the handler never run" + (wrong.isEmpty() ? "" : ": " + wrong), wrong.isEmpty() && exact >= 90);
        check("  the " + folders + " folders of files still get the longer paths (their handlers answer 404 themselves)", folders == 5);

        System.out.println("\n== 2. The 404 ==");
        Routes.Route root = all.stream().filter(r -> r.path().equals("/")).findFirst().orElseThrow();
        Marker rootRan = new Marker();
        HttpHandler slash = SSLWebServer.onlyItsPath("/", root.access(), rootRan);
        check("\"/\" itself still served", ask(slash, "/").status == 204 && rootRan.runs == 1);
        for (String path : List.of("/robots.txt", "/.git/config", "//home", "/nonexistent", "/index.php", "/wp-login.php")) {
            FakeExchange e = ask(slash, path);
            check("  " + path + ": the not-found page, 404", e.status == 404 && e.text().contains("<h1") && rootRan.runs == 1);
        }
        FakeExchange api = ask(slash, "/api/no-such-route");
        check("/api/no-such-route: 404 in JSON, with the text", api.status == 404
                && api.responseHeaders.getFirst("Content-Type").startsWith("application/json")
                && !api.json().getBoolean("success") && api.json().getString("error").equals(EN.getString("server.routeNotFound")));
        FakeExchange apiIt = ask(slash, "/api/no-such-route", "it-IT,it;q=0.9");
        check("  in Italian for an Italian browser", apiIt.status == 404 && apiIt.json().getString("error").equals(IT.getString("server.routeNotFound")));
        Routes.Route filesApi = all.stream().filter(r -> r.path().equals("/files_api")).findFirst().orElseThrow();
        FakeExchange apiRoute = ask(SSLWebServer.onlyItsPath(filesApi.path(), filesApi.access(), new Marker()), "/files_apix");
        check("an API's route outside /api/ (/files_api, here /files_apix): JSON too", filesApi.access().kind() == Access.Kind.API
                && apiRoute.status == 404 && apiRoute.responseHeaders.getFirst("Content-Type").startsWith("application/json"));

        FakeExchange page = ask(slash, "/robots.txt");
        String html = page.text();
        check("the page: text/html, the strict policy, never kept", page.responseHeaders.getFirst("Content-Type").startsWith("text/html")
                && Responses.STRICT_CSP.equals(page.responseHeaders.getFirst("Content-Security-Policy"))
                && "no-store".equals(page.responseHeaders.getFirst("Cache-Control")));
        String titleEn = EN.getString("notFound.title");
        check("  in English: lang, its title, one h1, its text, the link back to the panel", html.contains("<html lang=\"en\"")
                && html.contains("<title>" + titleEn + " - ") && count(html, "<h1") == 1 && html.contains(">" + titleEn + "</h1>")
                && html.contains(EN.getString("notFound.text")) && html.contains("href=\"/\"") && html.contains(EN.getString("notFound.back"))
                && "en".equals(page.responseHeaders.getFirst("Content-Language")));
        java.util.regex.Matcher inline = Pattern.compile("\\{\\{.{0,30}|<script>|<style|\\sstyle=|\\son[a-z]+=.{0,30}").matcher(html);
        String found = inline.find() ? inline.group() : "";
        check("  nothing left to fill, nothing written in it to run or to style" + (found.isEmpty() ? "" : ": " + found), found.isEmpty());
        FakeExchange pageIt = ask(slash, "/robots.txt", "it-IT,it;q=0.9");
        String italian = esc(IT.getString("notFound.title"));
        check("  in Italian for an Italian browser", pageIt.text().contains("<html lang=\"it\"") && pageIt.text().contains(">" + italian + "</h1>")
                && pageIt.text().contains(esc(IT.getString("notFound.text"))));
        FakeExchange cookie = new FakeExchange("GET", "/robots.txt", null);
        cookie.requestHeaders.set("Accept-Language", "it-IT,it;q=0.9");
        cookie.requestHeaders.set("Cookie", org.daemoxcp.web.i18n.I18n.COOKIE + "=en");
        slash.handle(cookie);
        check("  the language's cookie before the browser's language", cookie.text().contains("<html lang=\"en\""));
        Routes.Route index = all.stream().filter(r -> r.path().equals("/index")).findFirst().orElseThrow();
        FakeExchange indexX = ask(SSLWebServer.onlyItsPath("/index", index.access(), new Marker()), "/index/x");
        check("/index/x: the page, not the sign-in", indexX.status == 404 && indexX.text().contains(">" + titleEn + "</h1>")
                && !indexX.text().contains("btnPasskey"));

        System.out.println("\n== 3. The web part's forwarding ==");
        Routes.Route stats = all.stream().filter(r -> r.path().equals("/stats")).findFirst().orElseThrow();
        for (String path : List.of("/stats/x", "/statsx", "/stats/")) {
            FakeExchange e = ask(SSLWebServer.forwarding("/stats", stats.access()), path);
            check("  " + path + " on the route /stats (an API): 404 in JSON from the web part, nothing forwarded (no root part here)",
                    e.status == 404 && e.json().getString("error").equals(EN.getString("server.routeNotFound")));
        }

        System.out.println("\n== 4. The sources ==");
        String server = Files.readString(Path.of("src/main/java/org/daemoxcp/web/webserver/SSLWebServer.java"));
        List<String> contexts = new ArrayList<>();
        Matcher c = Pattern.compile("server\\.createContext\\(([^;]*);").matcher(server);
        while (c.find()) contexts.add(c.group(1));
        check("the server's routes: every createContext wraps its handler in onlyItsPath (" + contexts.size() + ")",
                contexts.size() == 2 && contexts.stream().allMatch(x -> x.contains("onlyItsPath(") || x.startsWith("path, forwarding(")));
        check("  the forwarding of the web part starts with onlyItsPath", server.contains(
                "return answered(route, onlyItsPath(route, access, withLanguage(refuseBanned(exchange -> forward(exchange, route, access)))));"));
        check("  the root part takes only the exact path, and no longer the longest route", server.contains("!r.route().equals(r.path())")
                && !server.contains("routeFor("));

        // Every address the pages and their scripts ask for is a route (or under a folder of files): one they asked for
        // with something after it would now be 404.
        Set<String> routes = new TreeSet<>();
        for (Routes.Route r : all) routes.add(r.path());
        Map<String, String> notAddresses = Map.of(
                "/DATABASE", "mysql-ssl.js: the database part of a JDBC address, shown to be copied",
                "/dns-deleted.json", "vhosts.js: a file inside a deleted site's archive, named in a hint");
        Pattern literal = Pattern.compile("(['\"`])(/[A-Za-z0-9_][A-Za-z0-9_./-]*)(?=\\1|\\?)");
        List<Path> sources = new ArrayList<>();
        try (Stream<Path> s = Files.walk(Path.of("src/main/resources/assets"))) { s.filter(p -> p.toString().endsWith(".js")).forEach(sources::add); }
        try (Stream<Path> s = Files.list(Path.of("src/main/resources/pages"))) { s.filter(p -> p.toString().endsWith(".html")).forEach(sources::add); }
        sources.add(Path.of("src/main/java/org/daemoxcp/web/content/Layout.java"));
        Set<String> unknown = new TreeSet<>(), named = new TreeSet<>(), seenNot = new TreeSet<>();
        for (Path f : sources) {
            Matcher m = literal.matcher(Files.readString(f));
            while (m.find()) {
                String p = m.group(2);
                if (notAddresses.containsKey(p)) { seenNot.add(p); continue; }
                named.add(p);
                if (!routes.contains(p) && routes.stream().noneMatch(r -> SSLWebServer.staticAsset(r) && p.startsWith(r)))
                    unknown.add(p + " (" + f.getFileName() + ")");
            }
        }
        check("every address the pages and their scripts use is a route: " + named.size() + " addresses"
                + (unknown.isEmpty() ? "" : ", not " + unknown), unknown.isEmpty() && named.size() >= 60);
        check("  the literals left out are text, and still there (otherwise the list is old): " + seenNot,
                seenNot.equals(notAddresses.keySet()));

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    /** The path with its first letter written as %XX, or null if it has none. */
    private static String encodeOneLetter(String path) {
        for (int i = 1; i < path.length(); i++) {
            char ch = path.charAt(i);
            if (Character.isLetter(ch)) return path.substring(0, i) + String.format("%%%02X", (int) ch) + path.substring(i + 1);
        }
        return null;
    }

    private static int count(String text, String what) {
        int n = 0;
        for (int i = text.indexOf(what); i >= 0; i = text.indexOf(what, i + 1)) n++;
        return n;
    }

    private static String esc(String text) {
        return org.daemoxcp.web.i18n.I18n.escapeHtml(text);
    }
}
