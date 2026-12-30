package org.daemoxcp.web.content;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The browser tests answer the pages with mock data written by hand. When the server renames a key and the mock keeps
 * the old one, the page that still reads the old name passes its test and is broken on the real panel: that is how
 * three keys (the verdict, the problems and the output, under their old Italian names) stayed in the pages from 16/10
 * to 24/11/2026.
 *
 * So every key of an object literal in tests/*-browser-test.js must be a name the server's code writes or reads: a
 * string literal somewhere in src/main/java. The only exceptions are the options of the tools that run the tests
 * (Playwright, Node, fetch), listed below each with its owner; the names the server passes through as another program
 * gives them (PASSED_THROUGH) and the placeholders of the pages' texts (TEXT_PLACEHOLDERS), each checked; and the tests
 * that answer nothing in the server's place (NO_SERVER_DATA, LIVE_PANEL), each with why.
 *
 * Usage, from the project root: java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.content.MockKeysTest
 */
public class MockKeysTest {

    /** Options of the test tools, never part of what the server sends or reads. */
    static final Map<String, String> TOOL_OPTIONS = Map.ofEntries(
            Map.entry("executablePath", "Playwright: chromium.launch"),
            Map.entry("width", "Playwright: viewport"),
            Map.entry("height", "Playwright: viewport"),
            // Found in src/main/java only by chance until CLASS-SPLIT.md stage 2e-ii (the pages' meta name="viewport").
            Map.entry("viewport", "Playwright: browser context"),
            Map.entry("locale", "Playwright: browser context"),
            Map.entry("ignoreHTTPSErrors", "Playwright: browser context"),
            Map.entry("userAgent", "Playwright: browser context"),
            Map.entry("fullPage", "Playwright: page.screenshot"),
            Map.entry("contentType", "Playwright: route.fulfill"),
            Map.entry("hasText", "Playwright: locator filter"),
            // The restart's lock: a click on a button the page shows as switched off (update-center-browser-test.js).
            Map.entry("force", "Playwright: page.click on an element that looks disabled"),
            Map.entry("colorScheme", "Playwright: browser context"),
            Map.entry("timezoneId", "Playwright: browser context"),
            Map.entry("isMobile", "Playwright: browser context"),
            Map.entry("hasTouch", "Playwright: browser context"),
            Map.entry("acceptDownloads", "Playwright: browser context"),
            Map.entry("has", "Playwright: locator filter"),
            Map.entry("clip", "Playwright: page.screenshot"),
            Map.entry("bubbles", "DOM: an event made by the test"),
            Map.entry("cancelable", "DOM: an event made by the test"),
            Map.entry("dataTransfer", "DOM: a DragEvent made by the test"),
            Map.entry("ch", "CodeMirror: a position in the text"),
            Map.entry("writeText", "DOM: the clipboard, put in the browser's place"),
            Map.entry("mimeType", "Playwright: page.setInputFiles"),
            Map.entry("buffer", "Playwright: page.setInputFiles"),
            Map.entry("accept", "panel-dialogs.js: answer a panel window"),
            Map.entry("protocol", "Chrome DevTools: virtual authenticator"),
            Map.entry("transport", "Chrome DevTools: virtual authenticator"),
            Map.entry("hasResidentKey", "Chrome DevTools: virtual authenticator"),
            Map.entry("hasUserVerification", "Chrome DevTools: virtual authenticator"),
            Map.entry("isUserVerified", "Chrome DevTools: virtual authenticator"),
            Map.entry("automaticPresenceSimulation", "Chrome DevTools: virtual authenticator"),
            Map.entry("cwd", "Node: child_process"),
            Map.entry("stdio", "Node: child_process"),
            Map.entry("encoding", "Node: child_process"),
            // The browser's own passkey, given in the page's place (confirm-once-browser-test.js): its answer as WebAuthn
            // shapes it, which the page converts (webauthnCredentialJson) before the server sees it.
            Map.entry("rawId", "WebAuthn: PublicKeyCredential in the browser"),
            Map.entry("response", "WebAuthn: PublicKeyCredential in the browser"),
            Map.entry("clientDataJSON", "WebAuthn: AuthenticatorAssertionResponse in the browser"),
            Map.entry("authenticatorData", "WebAuthn: AuthenticatorAssertionResponse in the browser"),
            Map.entry("userHandle", "WebAuthn: AuthenticatorAssertionResponse in the browser"),
            Map.entry("configurable", "JavaScript: Object.defineProperty"),
            // A date as the page writes it, computed by the test with Node's own Intl (database-certs-browser-test.js).
            Map.entry("day", "Intl.DateTimeFormat: toLocaleDateString"),
            Map.entry("year", "Intl.DateTimeFormat: toLocaleDateString"),
            Map.entry("minute", "Intl.DateTimeFormat (home-panel-browser-test.js)"),
            Map.entry("timeZone", "Intl.DateTimeFormat (home-panel-browser-test.js)"),
            Map.entry("dateStyle", "Intl.DateTimeFormat: toLocaleString (cloudflare-browser-test.js)"),
            Map.entry("timeStyle", "Intl.DateTimeFormat: toLocaleString (cloudflare-browser-test.js)"),
            Map.entry("method", "fetch, and the request log of the tests"),
            Map.entry("headers", "fetch"));

    static final String MYSQL_STATUS = "MySQL: SHOW GLOBAL STATUS, passed through by MysqlConfigApi.getStatus";

    /**
     * Names the server passes through as another program gives them, never written in its code: the page reads them as
     * they come (the MySQL page's status summary, MAIL-PARITY.md stage 6). Checked below: the code still passes them.
     */
    static final Map<String, String> PASSED_THROUGH = Map.ofEntries(
            Map.entry("Threads_connected", MYSQL_STATUS),
            Map.entry("Threads_running", MYSQL_STATUS),
            Map.entry("Queries", MYSQL_STATUS),
            Map.entry("Uptime", MYSQL_STATUS),
            Map.entry("Bytes_received", MYSQL_STATUS),
            Map.entry("Bytes_sent", MYSQL_STATUS),
            Map.entry("Slow_queries", MYSQL_STATUS));

    /**
     * Placeholders of the pages' texts (lang/*.json), filled by the page's own script: a test builds the text it expects
     * with them. Each with its text's key, checked below: the text must still have it.
     */
    static final Map<String, String> TEXT_PLACEHOLDERS = Map.ofEntries(
            Map.entry("cpu", "serverPage.limits.what"));

    /**
     * What one test names for itself, never sent to a page nor read from one: what it measures there, and the made-up
     * server it answers with (its folders and files). Only for that test: the same name in another one is still checked.
     */
    static final Map<String, Set<String>> OWN_NAMES = Map.of(
            "home-panel-browser-test.js", Set.of("box", "controls", "datetime", "expanded", "hidden", "icon", "scroll", "stacked"),
            "files-browser-test.js", Set.of("children", "plugins", "themes", "pieces", "wrap", "pane", "over", "href"));

    /**
     * Browser tests that neither answer the pages nor send the server anything: their object literals are their own
     * (measurements, options of the libraries they drive), not the server's data. Each with why; a test listed here
     * that starts answering or sending requests fails the check below and comes back under the rule.
     */
    static final Map<String, String> NO_SERVER_DATA = Map.of(
            "contrast-browser-test.js", "measures the colours of the pages PageGenerator writes, opened as files");

    /**
     * Browser tests that drive the real panel of a test machine and answer nothing in its place: what they send goes to
     * the real server, which refuses a wrong key itself, and their object literals are their own (what they measure in
     * the page, the requests they log). Each with why; one that starts answering the pages (route, fulfill) fails the
     * check below and comes back under the rule.
     */
    static final Map<String, String> LIVE_PANEL = Map.of(
            "session-idle-browser-test.js", "signs in on a test machine's panel with a test passkey, and measures its pages",
            "page-names-browser-test.js", "signs in on a test machine's panel with a test passkey, and reads its pages' scripts",
            "touch-motion-browser-test.js", "signs in on a test machine's panel with a test passkey, and measures its pages under "
                    + "a finger and with less motion",
            "headings-browser-test.js", "signs in on a test machine's panel with a test passkey, and reads its pages' outline",
            "brand-icons-browser-test.js", "reads a test machine's sign-in page and icons, public, without signing in",
            "icons-browser-test.js", "signs in on a test machine's panel with a test passkey, and reads its pages' icons");

    /** What a test that answers the pages in the server's place has in its source. */
    static final Pattern ANSWERS = Pattern.compile("fulfill\\(|\\.route\\(");

    /** What a test that answers the pages or sends the server something has in its source. */
    static final Pattern SERVER_TRAFFIC = Pattern.compile("fulfill\\(|fetch\\(|\\.request\\b|panelPost|sysApi\\(|\\.route\\(");

    static final Pattern KEY = Pattern.compile("[{,]\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*:(?!:)");
    static final Pattern LITERAL = Pattern.compile("\"([A-Za-z_][A-Za-z0-9_]*)\"");

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    public static void main(String[] args) throws Exception {
        Set<String> serverNames = new TreeSet<>();
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            for (Path f : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".java"))::iterator) {
                Matcher m = LITERAL.matcher(Files.readString(f));
                while (m.find()) serverNames.add(m.group(1));
            }
        }
        List<Path> tests = new ArrayList<>();
        try (Stream<Path> files = Files.list(Path.of("tests"))) {
            files.filter(p -> p.getFileName().toString().endsWith("-browser-test.js")).sorted().forEach(tests::add);
        }

        System.out.println("\n== The keys of the browser tests' mock data ==");
        check(tests.size() + " browser tests read, " + serverNames.size() + " names in the server's code",
                tests.size() >= 10 && serverNames.size() > 1000);
        Set<String> unusedOptions = new TreeSet<>(TOOL_OPTIONS.keySet());
        OWN_NAMES.forEach((test, names) -> names.forEach(n -> unusedOptions.add(test + " " + n)));
        unusedOptions.addAll(PASSED_THROUGH.keySet());
        unusedOptions.addAll(TEXT_PLACEHOLDERS.keySet());
        check("MySQL's status passed through as MySQL names it (" + PASSED_THROUGH.size() + " names the MySQL page reads)",
                Files.readString(Path.of("src/main/java/org/daemoxcp/web/handlers/mysql/MysqlConfigApi.java"))
                        .contains("status.put(rs.getString(\"Variable_name\"), rs.getString(\"Value\"));"));
        org.json.JSONObject english = new org.json.JSONObject(Files.readString(Path.of("src/main/resources/lang/en.json")));
        Set<String> lostPlaceholders = new TreeSet<>();
        TEXT_PLACEHOLDERS.forEach((name, text) -> { if (!english.optString(text).contains("{" + name + "}")) lostPlaceholders.add(name + " in " + text); });
        check("every placeholder in the list is still in its text" + (lostPlaceholders.isEmpty() ? "" : ": not " + lostPlaceholders),
                lostPlaceholders.isEmpty());
        for (Path test : tests) {
            String source = Files.readString(test);
            String why = NO_SERVER_DATA.get(test.getFileName().toString());
            if (why != null) {
                Matcher traffic = SERVER_TRAFFIC.matcher(source);
                boolean none = !traffic.find();
                check(test.getFileName() + ": no server data, its objects are its own (" + why + ")"
                        + (none ? "" : "; but it has \"" + traffic.group() + "\": its keys must be checked again"), none);
                continue;
            }
            String live = LIVE_PANEL.get(test.getFileName().toString());
            if (live != null) {
                Matcher answers = ANSWERS.matcher(source);
                boolean none = !answers.find();
                check(test.getFileName() + ": the real panel, nothing answered in its place (" + live + ")"
                        + (none ? "" : "; but it has \"" + answers.group() + "\": its keys must be checked again"), none);
                continue;
            }
            Map<String, Integer> unknown = new TreeMap<>();
            int keys = 0;
            for (Matcher m = KEY.matcher(source); m.find(); ) {
                String key = m.group(1);
                keys++;
                if (TOOL_OPTIONS.containsKey(key) || PASSED_THROUGH.containsKey(key) || TEXT_PLACEHOLDERS.containsKey(key)) {
                    unusedOptions.remove(key);
                    continue;
                }
                if (OWN_NAMES.getOrDefault(test.getFileName().toString(), Set.of()).contains(key)) {
                    unusedOptions.remove(test.getFileName() + " " + key);
                    continue;
                }
                if (!serverNames.contains(key))
                    unknown.putIfAbsent(key, (int) source.substring(0, m.start()).chars().filter(c -> c == '\n').count() + 1);
            }
            check(test.getFileName() + ": " + keys + " keys, all known to the server"
                    + (unknown.isEmpty() ? "" : "; unknown (key=line): " + unknown), unknown.isEmpty());
        }
        // An option nobody uses any more is an exception left open for a mock key with the same name.
        check("every tool option, name passed through and placeholder in the lists is still used"
                + (unusedOptions.isEmpty() ? "" : ": not used " + unusedOptions),
                unusedOptions.isEmpty());

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
