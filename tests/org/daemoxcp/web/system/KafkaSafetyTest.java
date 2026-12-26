package org.daemoxcp.web.system;

import com.sun.net.httpserver.HttpServer;
import org.json.JSONArray;
import org.json.JSONObject;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.daemoxcp.web.handlers.kafka.KafkaApi;

/**
 * Kafka and Debezium made safe (26/11/2026), without Kafka: Connect is a local HTTP server here.
 *
 * <ol>
 *   <li>KafkaConnect: a connector name with shell characters is never used (it ran as root through curl in sh -c);
 *       a name goes into a path encoded; a 404 or a 409 is not "done"; Connect that does not answer is said; the
 *       configuration in a log has no password; a free database.server.id; the time zone.</li>
 *   <li>SiteUserGrants: the replication rights read from SHOW GRANTS; who loses them (not the users a connector uses).</li>
 *   <li>DebeziumUser: the name of a connector's own MySQL user (at most 32 characters, one per connector), which users
 *       the panel may drop, what counts as this machine.</li>
 *   <li>The parameters of a connector: a remote MySQL needs an encrypted connection.</li>
 *   <li>Kafka's leftover processes after a stop: the kafka user's, by PID.</li>
 *   <li>install_kafka.sh: no pkill, the data emptied only when asked, Debezium checked against its SHA-512, errors that
 *       end the script, no login shell, the lock put back on every exit.</li>
 *   <li>The sources: no pkill by a pattern or killall anywhere (PidFiles ends a part's own user by number), Kafka Connect
 *       only through KafkaConnect.</li>
 * </ol>
 *
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.KafkaSafetyTest
 */
public class KafkaSafetyTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    public static void main(String[] args) throws Exception {
        // "script": only part 5, which also runs against a jar of before (falsification: it must fail there).
        if (args.length > 0 && args[0].equals("script")) {
            script();
            System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
            System.exit(failed == 0 ? 0 : 1);
        }
        connect();
        grants();
        users();
        params();
        processes();
        script();
        sources();
        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static void connect() throws Exception {
        System.out.println("== 1. Kafka Connect from Java ==");
        Map<String, String> configs = new ConcurrentHashMap<>();
        configs.put("mysql-shop-1764150000000", new JSONObject().put("database.user", "cdc_shop_0123456789ab")
                .put("database.password", "s3cret").put("database.server.id", "50001").toString());
        configs.put("mysql-blog", new JSONObject().put("database.user", "blog").put("database.server.id", "50002").toString());
        List<String> seen = java.util.Collections.synchronizedList(new ArrayList<>());
        HttpServer fake = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        fake.createContext("/", ex -> {
            String path = ex.getRequestURI().getRawPath();
            seen.add(ex.getRequestMethod() + " " + path);
            int code = 200;
            String body;
            if (path.equals("/connectors")) {
                body = new JSONArray().put("mysql-shop-1764150000000").put("mysql-blog").put("x;touch${IFS}/tmp/p;").toString();
            } else if (path.endsWith("/config")) {
                String n = path.substring("/connectors/".length(), path.length() - "/config".length());
                body = configs.getOrDefault(n, "{}");
            } else if (path.equals("/connectors/mysql-gone")) {
                code = 404; body = "{\"error_code\":404}";
            } else if (path.equals("/connectors/mysql-blog") && ex.getRequestMethod().equals("DELETE")) {
                code = 204; body = "";
            } else if (path.endsWith("/restart")) {
                code = 409; body = "{\"error_code\":409,\"message\":\"rebalance\"}";
            } else {
                body = "{}";
            }
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(code, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        fake.start();
        String saved = KafkaConnect.base;
        KafkaConnect.base = "http://127.0.0.1:" + fake.getAddress().getPort();
        try {
            List<String> names = KafkaConnect.connectors();
            check("the connectors: the two with a name the panel accepts, never the one with shell characters",
                    names != null && names.equals(List.of("mysql-shop-1764150000000", "mysql-blog")));
            check("a name with shell characters has no path at all", KafkaConnect.connectorPath("x;touch /tmp/p", "/status") == null
                    && KafkaConnect.connectorPath("a b", null) == null && KafkaConnect.connectorPath("", null) == null);
            check("a valid name goes into the path as it is", "/connectors/mysql-blog/status".equals(KafkaConnect.connectorPath("mysql-blog", "/status")));
            check("DELETE answered 404: not done (curl -s said done)", !KafkaConnect.delete(KafkaConnect.connectorPath("mysql-gone", null)).ok());
            check("a restart answered 409 (a rebalance): not done", !KafkaConnect.post(KafkaConnect.connectorPath("mysql-blog", "/tasks/0/restart"), "").ok());
            int id = KafkaConnect.freeServerId();
            check("a free database.server.id: 50000-99999, not one a connector uses (" + id + ")", id >= 50000 && id < 100000 && id != 50001 && id != 50002);
            check("  reading every connector's configuration, nothing was ever asked about the name with shell characters",
                seen.stream().anyMatch(x -> x.endsWith("/mysql-blog/config")) && seen.stream().noneMatch(x -> x.contains("touch")));
            seen.clear();
            check("deleted with its user: a site's user (blog) is never dropped, only the connector goes",
                    KafkaConnect.deleteWithItsUser("mysql-blog") && seen.contains("GET /connectors/mysql-blog/config")
                            && seen.contains("DELETE /connectors/mysql-blog"));
            check("  a connector Connect does not have: not deleted (404)", !KafkaConnect.deleteWithItsUser("mysql-gone"));
            check("  a name with shell characters: nothing asked at all", !KafkaConnect.deleteWithItsUser("x;touch /tmp/p")
                    && seen.stream().noneMatch(x -> x.contains("touch")));
            seen.clear();
            KafkaConnect.dropUserIfNoConnector("mysql-blog", "blog");
            check("after a failed creation, a user that is not the connector's own: not even looked at", seen.isEmpty());
            KafkaConnect.dropUserIfNoConnector("mysql-shop-1764150000000", "cdc_shop_0123456789ab");
            check("  its own user while Connect has the connector after all (a late answer): kept, Connect was asked",
                    seen.equals(List.of("GET /connectors/mysql-shop-1764150000000")));
            check("Connect is up: GET / answered 200", KafkaConnect.up());
            String cfg = new JSONObject().put("database.password", "s3cret").put("database.ssl.keystore.password", "k3y")
                    .put("database.ssl.truststore.password", "t5t").put("database.user", "u").toString();
            String red = KafkaConnect.redacted(cfg);
            check("a configuration in a log: no password, the rest as it is", !red.contains("s3cret") && !red.contains("k3y") && !red.contains("t5t")
                    && red.contains("\"database.user\":\"u\""));
        } finally {
            fake.stop(0);
            KafkaConnect.base = "http://127.0.0.1:1";
        }
        check("Connect that does not answer: null, not an empty list (nothing is decided on it)", KafkaConnect.connectors() == null);
        KafkaConnect.base = saved;
        check("the time zone: the server's, where MySQL runs", java.time.ZoneId.systemDefault().getId().equals(KafkaConnect.timeZone()));
    }

    static void grants() {
        System.out.println("\n== 2. The sites' MySQL users ==");
        Set<String> r = SiteUserGrants.cdcRights(List.of(
                "GRANT RELOAD, REPLICATION SLAVE, REPLICATION CLIENT ON *.* TO `shop`@`%`",
                "GRANT ALL PRIVILEGES ON `shop`.* TO `shop`@`%`"));
        check("SHOW GRANTS of a site user of before: RELOAD, REPLICATION SLAVE, REPLICATION CLIENT on *.*",
                r.equals(Set.of("RELOAD", "REPLICATION SLAVE", "REPLICATION CLIENT")));
        check("  its own database's rights do not count", SiteUserGrants.cdcRights(List.of("GRANT ALL PRIVILEGES ON `shop`.* TO `shop`@`%`")).isEmpty());
        check("  ALL PRIVILEGES on *.* has them all", SiteUserGrants.cdcRights(List.of("GRANT ALL PRIVILEGES ON *.* TO `x`@`%`")).size() == 3);
        check("  USAGE on *.* has none", SiteUserGrants.cdcRights(List.of("GRANT USAGE ON *.* TO `blog`@`%`")).isEmpty());
        Map<String, Set<String>> held = new java.util.LinkedHashMap<>();
        held.put("shop", Set.of("RELOAD", "REPLICATION SLAVE"));
        held.put("blog", Set.of("REPLICATION CLIENT"));
        held.put("wiki", Set.of());
        Map<String, Set<String>> rev = SiteUserGrants.toRevoke(held, Set.of("blog"));
        check("who loses them: shop; not blog (a connector logs in with it), not wiki (nothing to take)",
                rev.keySet().equals(Set.of("shop")));
    }

    static void users() {
        System.out.println("\n== 3. A MySQL user of its own for each connector ==");
        String a = DebeziumUser.nameFor("mysql-shop-1764150000000", "shop"), b = DebeziumUser.nameFor("mysql-shop-1764150099999", "shop");
        String l = DebeziumUser.nameFor("x-1", "a_database_name_far_longer_than_mysql_allows");
        check("cdc_<database>_<12 hex>, one per connector (" + a + ", " + b + ")", a.matches("cdc_shop_[0-9a-f]{12}") && !a.equals(b));
        check("  at most 32 characters, MySQL's limit (" + l.length() + ")", l.length() <= 32 && a.length() <= 32);
        check("  the same connector gives the same name", a.equals(DebeziumUser.nameFor("mysql-shop-1764150000000", "shop")));
        check("the panel drops only its own: a cdc_ user yes, a site's user or root never",
                DebeziumUser.isOwn(a) && !DebeziumUser.isOwn("shop") && !DebeziumUser.isOwn("root") && !DebeziumUser.isOwn("cdc_shop")
                        && !DebeziumUser.isOwn("cdc_x_0123456789ab`; DROP"));
        check("this machine: 127.0.0.1, localhost, ::1; another host is not", DebeziumUser.isLocal("127.0.0.1") && DebeziumUser.isLocal("localhost")
                && DebeziumUser.isLocal("::1") && !DebeziumUser.isLocal("db.example.com") && !DebeziumUser.isLocal(null));
        check("the users no connector uses: only cdc_ ones of the right shape, never a site's",
                DebeziumUser.unused(List.of(a, b, "shop", "root", "cdc_shop"), Set.of(a)).equals(List.of(b)));
        try {
            java.nio.file.Path root = java.nio.file.Files.createTempDirectory("kafka-backups");
            java.nio.file.Path one = java.nio.file.Files.createDirectory(root.resolve("20261126-101500"));
            java.nio.file.Files.writeString(one.resolve("connector-mysql-shop-1764150000000.json"),
                    new JSONObject().put("database.user", a).put("database.password", "x").toString());
            java.nio.file.Files.writeString(one.resolve("connector-broken.json"), "not json");
            java.nio.file.Files.writeString(one.resolve("meta.properties.before"), "{\"database.user\":\"other\"}");
            check("a user a saved connector names (the move to Kafka 4 creates it again) is kept; other files say nothing",
                    DebeziumUser.usersInBackups(root).equals(Set.of(a)));
            check("  no backup folder: nothing", DebeziumUser.usersInBackups(root.resolve("none")).isEmpty());
            try (var w = java.nio.file.Files.walk(root)) {
                w.sorted(java.util.Comparator.reverseOrder()).forEach(x -> x.toFile().delete());
            }
        } catch (java.io.IOException e) {
            check("the saved connectors read (" + e + ")", false);
        }
        String p = DebeziumUser.randomPassword();
        check("its password: 32 letters and digits, never twice the same", p.matches("[A-Za-z0-9]{32}") && !p.equals(DebeziumUser.randomPassword()));
    }

    static void params() {
        System.out.println("\n== 4. A connector's parameters ==");
        java.util.function.BiFunction<String, String, String> err = (host, ssl) ->
                KafkaApi.connectorParamsError("shop", host, 3306, "u", "shop", "shop", ssl);
        check("this machine's MySQL with preferred: accepted", err.apply("127.0.0.1", "preferred") == null);
        check("a remote MySQL with preferred or disabled: refused (the password could travel in clear text)",
                "server.kafka.param.sslRemote".equals(err.apply("db.example.com", "preferred"))
                        && "server.kafka.param.sslRemote".equals(err.apply("db.example.com", "disabled")));
        check("  with required or verify_identity: accepted", err.apply("db.example.com", "required") == null
                && err.apply("db.example.com", "verify_identity") == null);
    }

    static void processes() {
        System.out.println("\n== 5. Kafka's leftover processes, by PID ==");
        check("the PIDs of ps -U kafka -o pid=: numbers only, never 0 or 1",
                KafkaProcesses.parsePids("  812\n 1044\nPID\n\n1\n0\nabc\n").equals(List.of(812L, 1044L)));
        check("  nothing from an empty or missing output", KafkaProcesses.parsePids("").isEmpty() && KafkaProcesses.parsePids(null).isEmpty());
    }

    static void sources() throws Exception {
        System.out.println("\n== 7. The panel's sources ==");
        java.nio.file.Path root = java.nio.file.Path.of("src/main/java/org/daemoxcp/web");
        if (!java.nio.file.Files.isDirectory(root)) {
            check("the sources are next to the test (src/, as tests/README.md says)", false);
            return;
        }
        List<String> pkill = new ArrayList<>(), connect = new ArrayList<>();
        try (var files = java.nio.file.Files.walk(root)) {
            for (java.nio.file.Path p : files.filter(x -> x.toString().endsWith(".java")).toList()) {
                String name = p.getFileName().toString();
                List<String> code = java.nio.file.Files.readAllLines(p).stream().map(String::trim)
                        .filter(l -> !l.startsWith("//") && !l.startsWith("*") && !l.startsWith("/*") && !l.startsWith("#")
                                && !l.startsWith("\"#") && !l.startsWith("+ \"#")).toList();
                for (String l : code) {
                    // pkill only by a user's number, with no pattern: PidFiles.endAll, a stopped part's own user, in no jail;
                    // SiteUser.removeUser, a deleted site's own user (its cron jobs and what they left), real and effective.
                    boolean byUser = name.equals("PidFiles.java")
                            && l.matches(".*\"/bin/pkill\", \"-KILL\", \"-j\", \"none\", \"-U\", user\\);.*")
                            || name.equals("SiteUser.java")
                            && l.matches("os\\.run\\(\"/bin/pkill\", \"-KILL\", \"-[Uu]\", String\\.valueOf\\(u\\.get\\(\\)\\.uid\\(\\)\\)\\);");
                    if ((l.matches(".*\\bpkill\\b.*") && !byUser) || l.matches(".*\\bkillall\\b.*")) pkill.add(name + ": " + l);
                    if (!name.equals("KafkaConnect.java") && !name.equals("PanelContent.java") && !name.equals("Services.java")
                            && !name.equals("KafkaScript.java") && l.contains(":8083")) connect.add(name + ": " + l);
                    // Any file but KafkaConnect's: the handlers left SSLWebServer for files of their own (CLASS-SPLIT.md, stage 1).
                    if (l.contains("HttpURLConnection") && !name.equals("KafkaConnect.java") && l.contains("8083")) connect.add(name + ": " + l);
                }
            }
        }
        for (String l : pkill) System.out.println("           " + l);
        check("no pkill by a pattern or killall in the panel (it ended every process with the word in its command line);"
                + " only PidFiles' pkill -U of a part's own user and SiteUser's of a deleted site's user", pkill.isEmpty());
        for (String l : connect) System.out.println("           " + l);
        check("Kafka Connect only through KafkaConnect (names checked, statuses read, time limits)", connect.isEmpty());
        StringBuilder web = new StringBuilder();
        for (String dir : List.of("webserver", "handlers"))
            try (var files = java.nio.file.Files.walk(root.resolve(dir))) {
                for (java.nio.file.Path p : files.filter(x -> x.toString().endsWith(".java")).toList()) web.append(java.nio.file.Files.readString(p));
            }
        check("  no Kafka Connect address of its own left in the web server or its handlers", web.indexOf("class KafkaApi") > 0
                && web.indexOf("class KafkaEventStream") > 0 && web.indexOf("KAFKA_CONNECT_URL") < 0);
    }

    static void script() {
        System.out.println("\n== 6. install_kafka.sh ==");
        String s = new org.daemoxcp.web.scripts.KafkaScript().getScriptContent();
        String commands = s.lines().filter(l -> !l.trim().startsWith("#")).collect(java.util.stream.Collectors.joining("\n"));
        check("no pkill (it killed every process with kafka in its command line); only a comment says why",
                !commands.contains("pkill") && s.contains("pkill"));
        String empty = "as_kafka /usr/bin/find \"${KAFKA_DATA:?}\" -mindepth 1 -delete";
        int reset = s.indexOf("KAFKA_RESET_DATA:-0}\" = \"1\""), rm = s.indexOf(empty);
        int other = s.indexOf("else", rm), fi = s.indexOf("fi\n", rm);
        check("the data emptied only inside the KAFKA_RESET_DATA=1 branch, as kafka", reset > 0 && rm > reset && other > rm
                && fi > other && s.indexOf(empty, rm + 1) < 0 && !s.contains("rm -rf \"${KAFKA_DATA"));
        check("Debezium: a mktemp folder, its SHA-512 checked, the plugin in use kept until the new one is good",
                s.contains("mktemp -d /tmp/debezium.") && s.contains("sha512 -q") && s.contains("DEBEZIUM_SHA512=\"81d43014")
                        && s.indexOf("debezium-connector-mysql.old") > s.indexOf("sha512 -q") && !s.contains("cd /tmp"));
        List<String> lines = s.lines().map(String::trim).toList();
        boolean allEnd = true;
        for (String error : List.of("could not be downloaded from Maven Central", "is not the published one", "older than 3.9",
                "after two minutes.", "CHECKS FAILED")) {
            int at = -1;
            for (int i = 0; i < lines.size(); i++) if (lines.get(i).startsWith("echo") && lines.get(i).contains(error)) { at = i; break; }
            int next = at;
            while (next >= 0 && next + 1 < lines.size() && lines.get(next + 1).startsWith("echo")) next++;
            boolean ends = at >= 0 && next + 1 < lines.size() && lines.get(next + 1).equals("exit 1");
            if (!ends) System.out.println("           does not end the script: " + error);
            allEnd &= ends;
        }
        check("errors end the script (download, checksum, Kafka too old, Kafka not answering, failed checks)", allEnd);
        check("the kafka user without a login shell", s.contains("-s /usr/sbin/nologin") && !s.contains("-s /bin/sh"));
        check("the pkg lock put back on every exit (trap)", s.contains("trap relock EXIT"));
        check("  and the plugin's download folder gone, whichever step failed",
                s.indexOf("if [ -n \"${WORK}\" ]; then rm -rf \"${WORK}\"; fi") > s.indexOf("relock() {") && s.indexOf("WORK=\"\"") < s.indexOf("relock() {"));
        check("Kafka older than 3.9 refused", s.contains("older than 3.9"));
        check("Kafka's rolled logs removed after 14 days", s.contains("-mtime +14 -delete"));
    }
}
