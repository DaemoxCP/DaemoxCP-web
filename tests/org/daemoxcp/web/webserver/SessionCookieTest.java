package org.daemoxcp.web.webserver;

import org.daemoxcp.web.system.FakeExchange;
import org.json.JSONObject;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * The session cookie read once for the whole panel (SessionCookie, CLASS-SPLIT.md stage 3d). Until 28/11/2026 every
 * handler had its own copy (39, in ten versions), most reading the cookie's name from the database into a static field
 * that every request shared, and splitting the header in its own way.
 *
 *  1. the reading: among other cookies, with spaces, a name that begins like another, two Cookie headers, a value
 *     with "=", nothing or no name;
 *  2. the name from the panel's configuration (WebConfig), the default one without it;
 *  3. in the sources: no handler reads the session cookie by itself (no getSessionCookie, no COOKIE_NAME, the
 *     database column with the name read only by WebConfig), and the access check reads it here.
 *
 * Run it from the project's folder (it reads src/):
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.webserver.SessionCookieTest
 */
public class SessionCookieTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static String read(String name, String... headers) {
        return SessionCookie.token(headers == null ? null : List.of(headers), name);
    }

    public static void main(String[] args) throws Exception {
        System.out.println("== 1. The reading ==");
        check("the cookie alone", "abc".equals(read("Web_Java", "Web_Java=abc")));
        check("among others, with spaces", "abc".equals(read("Web_Java", "theme=dark;  Web_Java = abc ; lang=it")));
        check("a name that begins like it is another cookie", "abc".equals(read("Web_Java", "Web_Java_old=zzz; Web_Java=abc"))
                && read("Web_Java", "Web_Java_old=zzz; xWeb_Java=yyy") == null);
        check("two Cookie headers: found in the second", "abc".equals(read("Web_Java", "lang=it", "Web_Java=abc")));
        check("a value with '=': everything after the first", "a=b=".equals(read("Web_Java", "Web_Java=a=b=")));
        check("no such cookie, no headers, no name: null", read("Web_Java", "lang=it") == null
                && SessionCookie.token(null, "Web_Java") == null && read("", "=abc") == null && read(null, "Web_Java=abc") == null);
        check("a pair without a name or without '=' is skipped", "abc".equals(read("Web_Java", "=x; junk; Web_Java=abc")));

        System.out.println("\n== 2. The name from the configuration ==");
        Supplier<JSONObject> before = WebConfig.useSource(() -> new JSONObject().put("cookie_name", "Panel_k8"));
        try {
            FakeExchange.cookie = "Web_Java=old; Panel_k8=tok123";
            check("the configured name", "Panel_k8".equals(SessionCookie.name())
                    && "tok123".equals(SessionCookie.token(new FakeExchange("GET", "/stats", null).withCookie())));
            WebConfig.useSource(() -> new JSONObject());
            check("no name configured: the default one (Web_Java)", "Web_Java".equals(SessionCookie.name())
                    && "old".equals(SessionCookie.token(new FakeExchange("GET", "/stats", null).withCookie())));
            FakeExchange.cookie = null;
            check("a request without cookies: null", SessionCookie.token(new FakeExchange("GET", "/stats", null)) == null);
        } finally {
            WebConfig.useSource(before);
        }

        System.out.println("\n== 3. In the sources ==");
        Path src = Path.of("src/main/java");
        if (!Files.isDirectory(src)) {
            check("the sources are here (run it from the project's folder)", false);
        } else {
            List<String> copies = new ArrayList<>(), column = new ArrayList<>();
            try (Stream<Path> all = Files.walk(src)) {
                for (Path f : all.filter(p -> p.toString().endsWith(".java")).toList()) {
                    String t = Files.readString(f), rel = src.relativize(f).toString();
                    if (!rel.endsWith("webserver/SessionCookie.java")
                            && (t.contains("getSessionCookie") || t.contains("COOKIE_NAME") || t.contains("sessionIdOf("))) copies.add(rel);
                    if (t.contains("\"panel_sessions_prefix\"") && !rel.endsWith("webserver/WebConfig.java")
                            && !rel.startsWith("org/daemoxcp/web/db/") && !rel.startsWith("org/daemoxcp/web/gui/")) column.add(rel);
                }
            }
            check("no copy of the reading left (getSessionCookie, COOKIE_NAME, sessionIdOf)" + (copies.isEmpty() ? "" : ": " + copies), copies.isEmpty());
            check("the cookie's name read from the database only by WebConfig (and the database layer, the console's form)"
                    + (column.isEmpty() ? "" : ": " + column), column.isEmpty());
            check("the access check reads it here (SessionView)", Files.readString(src.resolve("org/daemoxcp/web/webserver/SessionView.java"))
                    .contains("SessionCookie.token(exchange)"));
        }
        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
