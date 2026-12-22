package org.daemoxcp.web.system;

import com.sun.net.httpserver.HttpServer;
import org.json.JSONObject;

import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

/**
 * The work part's download of a release for the panel's update (ReleaseDownload, ONE-CLICK-UPDATE.md stage 2): the four
 * files from a server of the test's own on 127.0.0.1, into a folder of the test's own. Each rule shown on a server that
 * breaks it: the files in place only whole and within their size, the files of an earlier download removed first and
 * everything removed when one file fails, a redirect followed only to https, the reasons a closed list, the limit of
 * time, one download at a time, a link in place of the folder refused; and the addresses: GitHub's, or for a test server
 * https or plain http to the loopback only. No root needed, nothing outside its folder touched, no network.
 *
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.ReleaseDownloadTest
 */
public class ReleaseDownloadTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    /** What the test server answers for each name: a status, a body, and how it behaves. */
    record Answer(int status, byte[] body, String location, boolean noLength, long stallMs) {
        static Answer ok(byte[] body) { return new Answer(200, body, null, false, 0); }
    }

    static final Map<String, Answer> ANSWERS = new ConcurrentHashMap<>();
    static final List<String> ASKED = new CopyOnWriteArrayList<>();

    static byte[] bytes(int n, char c) {
        byte[] b = new byte[n];
        java.util.Arrays.fill(b, (byte) c);
        return b;
    }

    static void release() {
        ANSWERS.clear();
        ANSWERS.put("daemoxcp-web-release.txt", Answer.ok("product=daemoxcp-web\nversion=9.9.9\n".getBytes()));
        ANSWERS.put("daemoxcp-web-release.txt.sig", Answer.ok(bytes(64, 's')));
        ANSWERS.put("daemoxcp-web-update.sh", Answer.ok("#!/bin/sh\necho update\n".getBytes()));
        ANSWERS.put("daemoxcp-web.jar", Answer.ok(bytes(300_000, 'j')));
    }

    static List<String> names(Path dir) throws Exception {
        try (var s = Files.list(dir)) {
            return s.map(p -> p.getFileName().toString()).sorted().toList();
        }
    }

    public static void main(String[] args) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.createContext("/", ex -> {
            String name = ex.getRequestURI().getPath().replaceFirst("^.*/", "");
            ASKED.add(ex.getRequestURI().getPath() + " " + ex.getRequestHeaders().getFirst("User-Agent"));
            Answer a = ANSWERS.get(name);
            try (ex) {
                if (a == null) { ex.sendResponseHeaders(404, -1); return; }
                if (a.location() != null) ex.getResponseHeaders().set("Location", a.location());
                if (a.status() != 200) { ex.sendResponseHeaders(a.status(), -1); return; }
                ex.sendResponseHeaders(200, a.noLength() ? 0 : a.body().length);
                OutputStream out = ex.getResponseBody();
                if (a.stallMs() > 0) {
                    out.write(a.body(), 0, Math.min(10, a.body().length));
                    out.flush();
                    Thread.sleep(a.stallMs());
                }
                out.write(a.body());
            } catch (Exception e) {
                // the client went away (a limit reached): nothing to answer
            }
        });
        server.start();
        Path base = Files.createTempDirectory("release-download-test.");
        Path into = Files.createDirectory(base.resolve("update-files"));
        URI dir = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/releases/v9.9.9/");
        try {
            files(dir, into);
            refusals(dir, into);
            limits(dir, into);
            addresses(base);
            atStart(base);
        } finally {
            server.stop(0);
            ((java.util.concurrent.ExecutorService) server.getExecutor()).shutdownNow();
            try (var walk = Files.walk(base)) {
                for (Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
            }
        }
        System.out.println(failed == 0 ? "\nALL PASSED" : "\nFAILED: " + failed);
        System.exit(failed == 0 ? 0 : 1);
    }

    // ---------------------------------------------------------------------------------------------------------------

    static void files(URI dir, Path into) throws Exception {
        System.out.println("== The four files of a release ==");
        release();
        Files.writeString(into.resolve("daemoxcp-web.jar"), "an earlier download's jar");
        Files.writeString(into.resolve(".daemoxcp-web.jar.4711.part"), "a download cut half way");
        Files.writeString(into.resolve("notes.txt"), "not the release's");
        ASKED.clear();
        JSONObject r = ReleaseDownload.download(dir, into, Duration.ofSeconds(30));
        check("downloaded: ok (" + r + ")", r.optBoolean("ok") && !r.has("error"));
        check("the four files in place, whole, the earlier one replaced, no temporary file left; another file untouched",
                names(into).equals(List.of("daemoxcp-web-release.txt", "daemoxcp-web-release.txt.sig", "daemoxcp-web-update.sh",
                        "daemoxcp-web.jar", "notes.txt"))
                        && java.util.Arrays.equals(Files.readAllBytes(into.resolve("daemoxcp-web.jar")), ANSWERS.get("daemoxcp-web.jar").body())
                        && Files.size(into.resolve("daemoxcp-web-release.txt.sig")) == 64);
        check("each the work part's alone (rw-------)", PosixFilePermissions.toString(
                Files.getPosixFilePermissions(into.resolve("daemoxcp-web.jar"), LinkOption.NOFOLLOW_LINKS)).equals("rw-------"));
        check("asked under v9.9.9/, with the panel's name as User-Agent, the jar last",
                ASKED.size() == 4 && ASKED.stream().allMatch(a -> a.startsWith("/releases/v9.9.9/") && a.endsWith(" " + Product.SLUG))
                        && ASKED.get(3).startsWith("/releases/v9.9.9/daemoxcp-web.jar "));
        check("the names root and the program expect", ReleaseDownload.names().equals(java.util.Set.of("daemoxcp-web-release.txt",
                "daemoxcp-web-release.txt.sig", "daemoxcp-web-update.sh", "daemoxcp-web.jar")));
        String program = new String(PanelUpdate.carried(), java.nio.charset.StandardCharsets.UTF_8);
        boolean same = true;
        for (ReleaseDownload.Wanted w : ReleaseDownload.FILES) {
            String limit = switch (w.name()) {
                case "daemoxcp-web-release.txt" -> "MAX_MANIFEST=" + w.max();
                case "daemoxcp-web-release.txt.sig" -> "SIG_SIZE=" + w.max();
                case "daemoxcp-web-update.sh" -> "MAX_SCRIPT=" + w.max();
                default -> "MAX_JAR=" + w.max();
            };
            if (!program.contains("\n" + limit)) { same = false; System.out.println("    not in the program: " + limit); }
        }
        check("the same size limits as the update program's", same);
    }

    static void refusals(URI dir, Path into) throws Exception {
        System.out.println("== A file that is not the release's: nothing kept ==");
        Object[][] cases = {
            {"daemoxcp-web.jar", new Answer(404, new byte[0], null, false, 0), "not_found"},
            {"daemoxcp-web.jar", new Answer(500, new byte[0], null, false, 0), "http_500"},
            {"daemoxcp-web-release.txt.sig", Answer.ok(bytes(63, 's')), "wrong_size"},
            {"daemoxcp-web-release.txt.sig", Answer.ok(bytes(65, 's')), "too_large"},
            {"daemoxcp-web-release.txt", Answer.ok(bytes(4097, 'm')), "too_large"},
            {"daemoxcp-web-release.txt", new Answer(200, bytes(5000, 'm'), null, true, 0), "too_large"},
            {"daemoxcp-web-update.sh", Answer.ok(new byte[0]), "wrong_size"},
            {"daemoxcp-web.jar", new Answer(302, new byte[0], "http://127.0.0.1:1/plain", false, 0), "redirect"},
            {"daemoxcp-web.jar", new Answer(302, new byte[0], "/releases/v9.9.9/elsewhere.jar", false, 0), "redirect"},
            {"daemoxcp-web.jar", new Answer(301, new byte[0], "file:///etc/passwd", false, 0), "redirect"},
            {"daemoxcp-web.jar", new Answer(302, new byte[0], null, false, 0), "redirect"},
        };
        for (Object[] c : cases) {
            release();
            Answer a = (Answer) c[1];
            ANSWERS.put((String) c[0], a);
            JSONObject r = ReleaseDownload.download(dir, into, Duration.ofSeconds(30));
            String what = c[0] + " answered " + a.status() + (a.location() != null ? " to " + a.location() : "") + " with " + a.body().length
                    + " bytes" + (a.noLength() ? " and no length" : "");
            check(what + ": " + c[2] + " (" + r.optString("error") + "), the file named, none of the four kept",
                    !r.optBoolean("ok") && c[2].equals(r.optString("error")) && c[0].equals(r.optString("file"))
                            && names(into).equals(List.of("notes.txt")));
        }
        check("every reason is in the closed list root reads", ReleaseDownload.ERROR.matcher("http_500").matches()
                && ReleaseDownload.ERROR.matcher("not_found").matches() && !ReleaseDownload.ERROR.matcher("<b>").matches()
                && !ReleaseDownload.ERROR.matcher("http_5000").matches());
    }

    static void limits(URI dir, Path into) throws Exception {
        System.out.println("== Time, one at a time, the folder ==");
        release();
        ANSWERS.put("daemoxcp-web.jar", new Answer(200, bytes(300_000, 'j'), null, false, 20_000));
        long t0 = System.nanoTime();
        CompletableFuture<JSONObject> slow = CompletableFuture.supplyAsync(() -> ReleaseDownload.download(dir, into, Duration.ofSeconds(3)));
        Thread.sleep(500);
        JSONObject second = ReleaseDownload.download(dir, into, Duration.ofSeconds(30));
        check("a second download while one runs: busy, nothing touched", !second.optBoolean("ok") && "busy".equals(second.optString("error")));
        JSONObject r = slow.get(30, TimeUnit.SECONDS);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        check("a server that stops sending: timeout at the limit (" + ms + " ms), none of the four kept",
                !r.optBoolean("ok") && "timeout".equals(r.optString("error")) && ms < 15_000 && names(into).equals(List.of("notes.txt")));

        release();
        Path link = into.getParent().resolve("link");
        Files.createSymbolicLink(link, into);
        r = ReleaseDownload.download(dir, link, Duration.ofSeconds(30));
        check("a link in place of the folder: no_folder, nothing written through it", !r.optBoolean("ok") && "no_folder".equals(r.optString("error"))
                && names(into).equals(List.of("notes.txt")));
        r = ReleaseDownload.download(dir, into.resolve("notes.txt"), Duration.ofSeconds(30));
        check("a file in place of the folder: no_folder", "no_folder".equals(r.optString("error")));
        r = ReleaseDownload.download(dir, into.getParent().resolve("missing"), Duration.ofSeconds(30));
        check("no folder: no_folder, not made by the work part (root makes it)", "no_folder".equals(r.optString("error"))
                && !Files.exists(into.getParent().resolve("missing")));
        r = ReleaseDownload.download(URI.create("http://127.0.0.1:1/releases/v9.9.9/"), into, Duration.ofSeconds(30));
        check("nobody answering: network", !r.optBoolean("ok") && "network".equals(r.optString("error")));
    }

    static void addresses(Path base) throws Exception {
        System.out.println("== Where the releases are taken from ==");
        check("a real server: GitHub's release downloads, https",
                ReleaseDownload.base("").toString().equals("https://github.com/DaemoxCP/DaemoxCP-web/releases/download/")
                        && ReleaseDownload.base(null).equals(ReleaseDownload.base("")));
        check("a test server: https anywhere, with its slash", "https://releases.example.org/r/".equals(String.valueOf(ReleaseDownload.base("https://releases.example.org/r"))));
        check("  plain http only to the loopback", ReleaseDownload.base("http://127.0.0.1:8099/r/") != null && ReleaseDownload.base("http://[::1]:8099/") != null
                && ReleaseDownload.base("http://example.org/r/") == null && ReleaseDownload.base("http://127.0.0.2/") == null
                && ReleaseDownload.base("http://localhost/") == null);
        boolean refused = true;
        for (String bad : new String[]{"ftp://example.org/", "file:///var/tmp/", "https://user:pw@example.org/", "https://example.org/?a=1",
                "https://example.org/#x", "https:///nohost", "https://example.org/a b", "javascript:alert(1)", "https://" + "a".repeat(300) + ".org/"}) {
            if (ReleaseDownload.base(bad) != null) { refused = false; System.out.println("    not refused: " + bad); }
        }
        check("  no other scheme, no user, no query, no fragment, no space, nothing over 300 characters", refused);

        URI from = URI.create("https://github.com/DaemoxCP/DaemoxCP-web/releases/download/v9.9.9/daemoxcp-web.jar");
        check("a redirect to https is followed", "https://objects.githubusercontent.com/x?sig=1".equals(String.valueOf(
                ReleaseDownload.redirect(from, "https://objects.githubusercontent.com/x?sig=1"))));
        check("  a relative one from https stays https", "https://github.com/a/b".equals(String.valueOf(ReleaseDownload.redirect(from, "/a/b"))));
        check("  to http, to another scheme, with a user, empty or with a space: not followed",
                ReleaseDownload.redirect(from, "http://evil.example/x") == null && ReleaseDownload.redirect(from, "file:///etc/passwd") == null
                        && ReleaseDownload.redirect(from, "https://u:p@evil.example/") == null && ReleaseDownload.redirect(from, "") == null
                        && ReleaseDownload.redirect(from, "https://a.example/b c") == null && ReleaseDownload.redirect(from, null) == null);

        System.out.println("== The internal call ==");
        boolean threw = true;
        for (String bad : new String[]{"", "latest", "9.9.9/../../x", "9.9.9 --x", "v9.9.9"}) {
            try {
                ReleaseDownload.downloadFor(new JSONObject().put("version", bad));
                threw = false;
            } catch (IllegalArgumentException expected) {
                // refused before anything
            }
        }
        check("a version that is not one: refused before any request", threw);
        System.setProperty("daemoxcp.web.update.releases", "http://example.org/r/");
        System.setProperty("daemoxcp.web.update.trustKey", "/var/tmp/key.pem");
        try {
            ReleaseDownload.downloadFor(new JSONObject().put("version", "9.9.9"));
            check("a test address that is neither https nor the loopback: refused", false);
        } catch (IllegalArgumentException expected) {
            check("a test address that is neither https nor the loopback: refused", true);
        } finally {
            System.clearProperty("daemoxcp.web.update.releases");
            System.clearProperty("daemoxcp.web.update.trustKey");
        }
        String main = Files.readString(Path.of("src/main/java/org/daemoxcp/web/WorkPartMain.java"));
        check("the work part answers it (WorkPartMain), and only the work part: root never downloads",
                main.contains("ReleaseDownload.CALL, org.daemoxcp.web.system.ReleaseDownload::downloadFor")
                        && !Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/PanelUpdate.java")).contains("HttpClient"));
        check("the hand-off folder is the panel's data folder's update-files", ReleaseDownload.folder().equals(Path.of("/var/db/daemoxcp-web/update-files")));
    }

    /** The work part's start: what an earlier download left, out; nothing else; silent when there is nothing. */
    static void atStart(Path base) throws Exception {
        System.out.println("\n== At the work part's start ==");
        Path into = Files.createDirectory(base.resolve("at-start"));
        for (ReleaseDownload.Wanted w : ReleaseDownload.FILES) Files.writeString(into.resolve(w.name()), "x");
        Files.writeString(into.resolve(".daemoxcp-web.jar.123456.part"), "x");
        Files.writeString(into.resolve("notes.txt"), "kept");
        Files.createDirectory(into.resolve("daemoxcp-web.jar.d"));
        int n = ReleaseDownload.clearAtStart(into);
        List<String> left;
        try (var l = Files.list(into)) { left = l.map(p -> p.getFileName().toString()).sorted().toList(); }
        check("the four files and a half download removed (" + n + ")", n == 5);
        check("  nothing else of the folder (" + left + ")", left.equals(List.of("daemoxcp-web.jar.d", "notes.txt")));
        check("  the second start finds nothing, and says nothing", ReleaseDownload.clearAtStart(into) == 0);
        Path link = base.resolve("at-start-link");
        Files.createSymbolicLink(link, into);
        Files.writeString(into.resolve("daemoxcp-web.jar"), "x");
        check("a link in the folder's place: left alone", ReleaseDownload.clearAtStart(link) == 0 && Files.exists(into.resolve("daemoxcp-web.jar")));
        check("a folder that is missing: nothing", ReleaseDownload.clearAtStart(base.resolve("none")) == 0);
        check("the work part does it at its start (WorkPartMain)", Files.readString(Path.of("src/main/java/org/daemoxcp/web/WorkPartMain.java"))
                .contains("org.daemoxcp.web.system.ReleaseDownload.clearAtStart();"));
    }
}
