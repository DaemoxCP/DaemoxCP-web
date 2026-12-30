package org.daemoxcp.web.system;

import org.json.JSONObject;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/**
 * The connectors of before log in with a MySQL user of their own (ConnectorOwnUsers, 19/12/2026).
 *
 *  1. which connectors move: Debezium's MySQL connector on this machine's MySQL (127.0.0.1, localhost, ::1), with one
 *     database, logged in with one of the panel's site users; never another machine's MySQL, a connector's own user
 *     (cdc_), MySQL's root or a user the panel does not know, several databases or a pattern, another connector class;
 *  2. a move that works: Debezium's keystore first, the user made for it (requiring the CA the keystore names) and
 *     checked as root before anything else, its password in the connector's file, the configuration with the new user,
 *     the file's reference, 127.0.0.1 and Debezium's keystore (verify_ca), everything else as it was; said as done,
 *     with the task's state; the password never in the log;
 *  3. a task that ran before and does not run with the new user: everything put back (the file's content of before,
 *     the configuration of before, the user dropped), said as a warning; a task that did not run before: the move
 *     stays, and the log says the task was so before;
 *  4. each step that fails stops there and undoes what came before it: the user not made, the user not there as
 *     Debezium needs it, the file not written, the configuration not taken; a configuration of before that Connect does not take
 *     back keeps the new user (severe), never a connector left with a dropped user;
 *  5. in the sources: the move runs in KafkaAuth's start work, after Kafka's password and the keystore's move, with the
 *     Kafka turn; SiteUserGrants reads the connectors' users after that work; the keystore's move has no thread of
 *     its own any more;
 *  6. the own user as root sees it, over MySQL's checked socket, never with a login of its password: the grants read
 *     (replication on every database, SELECT on its own), no JDBC URL in the class; with PANEL_SECRETS, on the VM's
 *     real MySQL, a user of DebeziumUser's made requiring Debezium's certificate, found ready, not without REPLICATION
 *     CLIENT, not when locked, its requirement read, changed and put back, a clause or a user not its own refused, none
 *     made without the CA's subject, dropped;
 *  7. a connector already on a user of its own bound to Debezium's certificate (bind): which are bound; the user made
 *     to require it before the configuration gets the keystore, or a restart when the configuration already has it;
 *     nothing done nor said when both already are; the task ran and does not run: both put back; each step that fails
 *     stops there and undoes what came before; the clause, what the user requires or the keystore not known: nothing.
 *
 * From the project's folder (it reads src/; without PANEL_SECRETS nothing real is touched):
 *   PANEL_SECRETS=/home/panel/config/panel-secrets.properties java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.ConnectorOwnUsersTest
 */
public class ConnectorOwnUsersTest {

    private static int failures = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failures++;
    }

    static final String SECRET_BEFORE = "#\npassword=SitePassword-Before-7781\n";
    static final String OWN_PASSWORD = "OwnPassword-New-5512";
    static final String NAME = "mysql-connector-1797651315562";

    /** The connector of before, as FreeBSD Web Panel made it with a client certificate (verify_ca and a keystore). */
    static JSONObject before() {
        return new JSONObject()
                .put("connector.class", "io.debezium.connector.mysql.MySqlConnector")
                .put("database.hostname", "127.0.0.1").put("database.port", "3306")
                .put("database.user", "alpha_user")
                .put("database.password", "${file:/usr/local/etc/kafka/auth/connector-" + NAME + ".properties:password}")
                .put("database.server.id", "184054").put("topic.prefix", "alpha_db")
                .put("database.include.list", "alpha_db").put("table.include.list", "alpha_db.notes")
                .put("database.ssl.mode", "verify_ca")
                .put("database.ssl.keystore", "/usr/local/etc/kafka/debezium-ssl/debezium-keystore.jks")
                .put("snapshot.mode", "initial");
    }

    // The fake world.
    static final List<String> did = new ArrayList<>();
    static final List<JSONObject> puts = new ArrayList<>();
    static final List<LogRecord> logs = new ArrayList<>();
    static final Deque<String> taskStates = new ArrayDeque<>();
    static final Map<String, String> secretFile = new HashMap<>();
    static final Map<String, String> userRequires = new HashMap<>();
    static boolean createWorks, accountWorks, secretWorks, keystoreWorks, requireWorks, restartWorks;
    static int putsAccepted;
    static String issuerNow;
    static int requiresAccepted;

    static final String CA = "/CN=MySQL_CA/O=Panel/C=IT";
    static final String BOUND = "REQUIRE SUBJECT '/CN=debezium/O=Panel/C=IT' AND ISSUER '" + CA + "'";
    static final String STORE_PW = "StorePassword-3391";
    static final String OWN = "cdc_alpha_db_0a1b2c3d4e5f";

    /** Debezium's keystore as root gives it. */
    static JSONObject ks() {
        return new JSONObject().put("keystore", "/usr/local/etc/kafka/debezium-ssl/debezium-keystore.jks")
                .put("truststore", "/usr/local/etc/kafka/debezium-ssl/debezium-truststore.jks").put("password", STORE_PW)
                .put("subject", DebeziumUser.CERT_SUBJECT).put("issuer", CA);
    }

    /** Whether a configuration gives Debezium's keystore and truststore with their password, verify_ca. */
    static boolean givesKeystore(JSONObject c) {
        return "verify_ca".equals(c.optString("database.ssl.mode"))
                && "/usr/local/etc/kafka/debezium-ssl/debezium-keystore.jks".equals(c.optString("database.ssl.keystore"))
                && "/usr/local/etc/kafka/debezium-ssl/debezium-truststore.jks".equals(c.optString("database.ssl.truststore"))
                && STORE_PW.equals(c.optString("database.ssl.keystore.password")) && STORE_PW.equals(c.optString("database.ssl.keystore.key.password"))
                && STORE_PW.equals(c.optString("database.ssl.truststore.password"));
    }

    /** A connector made by this panel before 19/12/2026 on a user of its own, without a client certificate. */
    static JSONObject ownBefore() {
        return new JSONObject(before().toString()).put("database.user", OWN).put("database.ssl.mode", "preferred")
                .put("database.password", "${file:/usr/local/etc/kafka/auth/connector-" + NAME + ".properties:password}");
    }

    static void world(String... states) {
        did.clear(); puts.clear(); logs.clear(); taskStates.clear(); secretFile.clear(); userRequires.clear();
        secretFile.put(NAME, SECRET_BEFORE);
        userRequires.put(OWN, "REQUIRE NONE");
        createWorks = accountWorks = secretWorks = keystoreWorks = requireWorks = restartWorks = true;
        putsAccepted = Integer.MAX_VALUE;
        requiresAccepted = Integer.MAX_VALUE;
        issuerNow = CA;
        for (String s : states) taskStates.add(s);
        ConnectorOwnUsers.keystore = () -> { did.add("keystore"); return keystoreWorks ? ks() : null; };
        ConnectorOwnUsers.storePassword = () -> STORE_PW;
        ConnectorOwnUsers.issuer = () -> issuerNow;
        ConnectorOwnUsers.requiredNow = u -> userRequires.get(u);
        ConnectorOwnUsers.require = (u, c) -> {
            did.add("require " + u + " " + c);
            if (!requireWorks || --requiresAccepted < 0) return false;
            userRequires.put(u, c);
            return true;
        };
        ConnectorOwnUsers.restart = n -> { did.add("restart " + n); return restartWorks; };
        ConnectorOwnUsers.createUser = (n, db, issuer) -> {
            did.add("create " + n + " " + db + " " + issuer);
            return createWorks ? new JSONObject().put("success", true).put("user", "cdc_alpha_db_0a1b2c3d4e5f").put("password", OWN_PASSWORD)
                    : new JSONObject().put("success", false).put("error", "MySQL 1396");
        };
        ConnectorOwnUsers.dropUser = u -> { did.add("drop " + u); return true; };
        ConnectorOwnUsers.accountReady = (u, db) -> { did.add("account " + u + " " + db); return accountWorks; };
        ConnectorOwnUsers.readSecret = n -> secretFile.get(n);
        ConnectorOwnUsers.secretRef = (n, p) -> {
            if (!secretWorks) throw new IllegalStateException("not written");
            did.add("secret " + n);
            secretFile.put(n, "#\npassword=" + p + "\n");
            return "${file:/usr/local/etc/kafka/auth/connector-" + n + ".properties:password}";
        };
        ConnectorOwnUsers.restoreSecret = (n, content) -> {
            did.add("restore " + n + " " + (content == null ? "removed" : content.equals(SECRET_BEFORE) ? "as before" : "other"));
            if (content == null) secretFile.remove(n); else secretFile.put(n, content);
        };
        ConnectorOwnUsers.putConfig = (n, c) -> {
            puts.add(new JSONObject(c.toString()));
            return puts.size() <= putsAccepted;
        };
        ConnectorOwnUsers.taskState = n -> taskStates.size() > 1 ? taskStates.poll() : taskStates.isEmpty() ? "" : taskStates.peek();
        ConnectorOwnUsers.settle = Duration.ZERO;
        ConnectorOwnUsers.pause = Duration.ZERO;
        ConnectorOwnUsers.patience = Duration.ofMillis(200);
    }

    static boolean logged(Level level, String... parts) {
        for (LogRecord r : logs) {
            if (r.getLevel() != level) continue;
            boolean all = true;
            for (String p : parts) all &= r.getMessage().contains(p);
            if (all) return true;
        }
        return false;
    }

    /** What the update program (daemoxcp-web-update, first_start) reads as a failure in any line of a start. */
    static final java.util.regex.Pattern UPDATE_BAD = java.util.regex.Pattern.compile("Exception|Both .* exist|FAILED|failed:");
    static final List<String> infoLines = new ArrayList<>();

    static boolean noPasswordLogged() {
        for (LogRecord r : logs)
            if (r.getMessage().contains(OWN_PASSWORD) || r.getMessage().contains("SitePassword-Before")) return false;
        return true;
    }

    public static void main(String[] args) throws Exception {
        Logger logger = Logger.getLogger(ConnectorOwnUsers.class.getName());
        logger.setUseParentHandlers(false);
        logger.addHandler(new Handler() {
            @Override public void publish(LogRecord r) { logs.add(r); if (r.getLevel() == Level.INFO) infoLines.add(r.getMessage()); }
            @Override public void flush() { }
            @Override public void close() { }
        });
        Set<String> sites = Set.of("alpha_user", "bravo_user", "user_q3lfet");

        System.out.println("== 1. Which connectors move");
        check("FreeBSD Web Panel's connector, a site's user on 127.0.0.1, one database", ConnectorOwnUsers.movable(before(), sites));
        check("  localhost too", ConnectorOwnUsers.movable(before().put("database.hostname", "localhost"), sites));
        check("  ::1 too", ConnectorOwnUsers.movable(before().put("database.hostname", "::1"), sites));
        check("  a database user of FreeBSD Web Panel's MySQL page (user_...)", ConnectorOwnUsers.movable(before().put("database.user", "user_q3lfet"), sites));
        check("not another machine's MySQL", !ConnectorOwnUsers.movable(before().put("database.hostname", "db.example.net"), sites));
        check("not a connector's own user", !ConnectorOwnUsers.movable(before().put("database.user", "cdc_alpha_db_0a1b2c3d4e5f"), Set.of("cdc_alpha_db_0a1b2c3d4e5f")));
        check("not MySQL's root", !ConnectorOwnUsers.movable(before().put("database.user", "root"), sites));
        check("not a user the panel does not know", !ConnectorOwnUsers.movable(before().put("database.user", "someone"), sites));
        check("not several databases", !ConnectorOwnUsers.movable(before().put("database.include.list", "alpha_db,bravo_db"), sites));
        check("not a pattern", !ConnectorOwnUsers.movable(before().put("database.include.list", "alpha.*"), sites));
        check("not without a database", !ConnectorOwnUsers.movable(before().put("database.include.list", ""), sites));
        check("not another connector class", !ConnectorOwnUsers.movable(before().put("connector.class", "io.debezium.connector.postgresql.PostgresConnector"), sites));
        check("not nothing", !ConnectorOwnUsers.movable(null, sites));
        check("the task's state from /status, \"\" without a task",
                "FAILED".equals(ConnectorOwnUsers.taskStateOf(new JSONObject("{\"connector\":{\"state\":\"RUNNING\"},\"tasks\":[{\"id\":0,\"state\":\"FAILED\"}]}")))
                && "".equals(ConnectorOwnUsers.taskStateOf(new JSONObject("{\"connector\":{\"state\":\"RUNNING\"},\"tasks\":[]}")))
                && "".equals(ConnectorOwnUsers.taskStateOf(null)));

        System.out.println("== 2. A move that works");
        world("RUNNING", "RUNNING");
        boolean moved = ConnectorOwnUsers.move(NAME, before());
        check("true", moved);
        check("Debezium's keystore first, then the user made for the connector and its database requiring the CA it names, then checked"
                + " as root, before anything else", did.size() >= 3 && did.get(0).equals("keystore")
                && did.get(1).equals("create " + NAME + " alpha_db " + CA) && did.get(2).equals("account cdc_alpha_db_0a1b2c3d4e5f alpha_db"));
        check("then its password in the connector's file", did.indexOf("secret " + NAME) == 3);
        check("one configuration put", puts.size() == 1);
        JSONObject after = puts.isEmpty() ? new JSONObject() : puts.get(0);
        check("  with the new user, the file's reference and 127.0.0.1",
                "cdc_alpha_db_0a1b2c3d4e5f".equals(after.optString("database.user"))
                && after.optString("database.password").equals("${file:/usr/local/etc/kafka/auth/connector-" + NAME + ".properties:password}")
                && "127.0.0.1".equals(after.optString("database.hostname")));
        check("  with Debezium's keystore and truststore, their password, MySQL checked with the panel's CA (verify_ca)", givesKeystore(after));
        JSONObject rest = new JSONObject(after.toString()), restBefore = before();
        for (String k : List.of("database.user", "database.password", "database.hostname", "database.ssl.mode", "database.ssl.keystore",
                "database.ssl.keystore.password", "database.ssl.keystore.key.password", "database.ssl.truststore", "database.ssl.truststore.password")) {
            rest.remove(k);
            restBefore.remove(k);
        }
        check("  everything else as it was (name, server id, topics, tables, snapshot)", rest.similar(restBefore));
        check("no user dropped, the file not put back", did.stream().noneMatch(d -> d.startsWith("drop ") || d.startsWith("restore ")));
        check("said as done: the user, the site's user, the task running",
                logged(Level.INFO, "DONE", NAME, "cdc_alpha_db_0a1b2c3d4e5f@127.0.0.1", "SELECT on alpha_db", "only with Debezium's certificate",
                        "no longer with the site user alpha_user", "its task runs"));
        check("no password in the log", noPasswordLogged());

        world("RUNNING", "RUNNING");
        JSONObject noTls = before().put("database.ssl.mode", "disabled");
        noTls.remove("database.ssl.keystore");
        ConnectorOwnUsers.move(NAME, noTls);
        check("a connector of before without TLS: Debezium's keystore and verify_ca (its own user requires the certificate)",
                !puts.isEmpty() && givesKeystore(puts.get(0)));

        System.out.println("== 3. The task");
        world("RUNNING", "FAILED");
        moved = ConnectorOwnUsers.move(NAME, before());
        check("a task that ran and does not run with the new user: false", !moved);
        check("  the file's content of before back, then the configuration of before, then the user dropped",
                did.contains("restore " + NAME + " as before") && puts.size() == 2 && puts.get(1).similar(before())
                && did.indexOf("drop cdc_alpha_db_0a1b2c3d4e5f") > did.indexOf("restore " + NAME + " as before")
                && SECRET_BEFORE.equals(secretFile.get(NAME)));
        check("  said as a warning, with the task's state", logged(Level.WARNING, "keeps the site user alpha_user", "does not run with its own (failed)", "put back as it was"));
        check("  no password in the log", noPasswordLogged());

        world("FAILED", "FAILED");
        moved = ConnectorOwnUsers.move(NAME, before());
        check("a task that had failed before and still has: the move stays", moved && puts.size() == 1 && did.stream().noneMatch(d -> d.startsWith("drop ")));
        check("  the log says it was so before", logged(Level.INFO, "DONE", "its task was failed before and is failed now, as before the move"));

        world("FAILED", "UNASSIGNED", "RUNNING");
        moved = ConnectorOwnUsers.move(NAME, before());
        check("a task that had failed and runs again with the new configuration: said so", moved && logged(Level.INFO, "DONE", "its task, failed before, runs again"));

        world("UNASSIGNED", "UNASSIGNED", "RUNNING", "RUNNING");
        moved = ConnectorOwnUsers.move(NAME, before());
        check("a task still restarting when the move starts: waited for, not taken as the state of before",
                moved && logged(Level.INFO, "DONE", "; its task runs") && !logged(Level.INFO, "unassigned"));

        world("", "");
        moved = ConnectorOwnUsers.move(NAME, before());
        check("a connector without a task: the move stays, said without a task", moved && logged(Level.INFO, "was without a task before"));

        System.out.println("== 4. A step that fails");
        world("RUNNING", "RUNNING");
        keystoreWorks = false;
        moved = ConnectorOwnUsers.move(NAME, before());
        check("Debezium's keystore not made: false, no user made, nothing else done", !moved && puts.isEmpty() && did.equals(List.of("keystore"))
                && logged(Level.WARNING, "keeps the site user alpha_user", "Debezium's keystore not made"));

        world("RUNNING", "RUNNING");
        createWorks = false;
        moved = ConnectorOwnUsers.move(NAME, before());
        check("the user not made: false, nothing else done", !moved && puts.isEmpty() && did.size() == 2 && SECRET_BEFORE.equals(secretFile.get(NAME)));
        check("  said, with MySQL's error code", logged(Level.WARNING, "keeps the site user alpha_user", "its own MySQL user was not made (MySQL 1396)"));

        world("RUNNING", "RUNNING");
        accountWorks = false;
        moved = ConnectorOwnUsers.move(NAME, before());
        check("the user not there as Debezium needs it: dropped, the file and the connector not touched",
                !moved && puts.isEmpty() && did.contains("drop cdc_alpha_db_0a1b2c3d4e5f") && !did.contains("secret " + NAME) && SECRET_BEFORE.equals(secretFile.get(NAME)));
        check("  said", logged(Level.WARNING, "is not there as Debezium needs it, dropped again"));

        world("RUNNING", "RUNNING");
        secretWorks = false;
        moved = ConnectorOwnUsers.move(NAME, before());
        check("the file not written: its content of before back, the user dropped, the connector not touched",
                !moved && puts.isEmpty() && did.contains("restore " + NAME + " as before") && did.contains("drop cdc_alpha_db_0a1b2c3d4e5f"));

        world("RUNNING", "RUNNING");
        putsAccepted = 0;
        moved = ConnectorOwnUsers.move(NAME, before());
        check("the configuration not taken: the file back, the user dropped, nothing put a second time",
                !moved && puts.size() == 1 && did.contains("restore " + NAME + " as before") && did.contains("drop cdc_alpha_db_0a1b2c3d4e5f")
                && logged(Level.WARNING, "Kafka Connect did not take the new configuration"));

        world("RUNNING", "FAILED");
        putsAccepted = 1;
        moved = ConnectorOwnUsers.move(NAME, before());
        check("the configuration of before not taken back: the new user stays (the connector logs in with it), severe",
                !moved && puts.size() == 2 && did.stream().noneMatch(d -> d.startsWith("drop ")) && logged(Level.SEVERE, "NOT put back", "keeps its own user cdc_alpha_db_0a1b2c3d4e5f"));

        world("RUNNING", "RUNNING");
        secretFile.remove(NAME);
        putsAccepted = 0;
        ConnectorOwnUsers.move(NAME, before());
        check("a connector that had no password file: the new one removed again", did.contains("restore " + NAME + " removed") && !secretFile.containsKey(NAME));
        check("no password in any log line of these steps", noPasswordLogged());

        bindChecks();

        check("no INFO line of all these moves and bindings (" + infoLines.size() + ") holds what the update program reads as a failure",
                infoLines.size() >= 10 && infoLines.stream().noneMatch(l -> UPDATE_BAD.matcher(l).find()));
        String program = Files.readString(Path.of("src/main/resources/upgrade/daemoxcp-web-update.sh"));
        check("  the update program's words, as this test knows them", program.contains("grep -nE '^(WARNING|SEVERE):|Exception|Both .* exist|FAILED|failed:'"));

        System.out.println("== 5. In the sources");
        Path src = Path.of("src/main/java/org/daemoxcp/web");
        String start = Files.readString(src.resolve("RootPartStart.java"));
        String auth = Files.readString(src.resolve("system/KafkaAuth.java"));
        String grants = Files.readString(src.resolve("system/SiteUserGrants.java"));
        String tls = Files.readString(src.resolve("handlers/kafka/DebeziumTls.java"));
        int kafka = start.indexOf("KafkaAuth.startAtBoot(() -> {"), keystore = start.indexOf("DebeziumTls.migrateTls();"),
                history = start.indexOf("KafkaAuth.moveConnectors();"),
                own = start.indexOf("ConnectorOwnUsers.moveAll();"), siteUsers = start.indexOf("SiteUserGrants.startAtBoot(");
        check("the start gives KafkaAuth the keystore's move, then the schema history's password, then the move to their own users",
                kafka > 0 && keystore > kafka && history > keystore && own > history);
        String turnOn = auth.substring(auth.indexOf("static boolean turnOn(boolean whole)"), auth.indexOf("static boolean kafkaAnswers("));
        check("  the schema history's password no longer given when Kafka's password is turned on (Connect cannot open the keystore of before yet)",
                !turnOn.contains("moveConnectors()") && auth.indexOf("moveConnectors()") == auth.lastIndexOf("moveConnectors()"));
        String moveHistory = auth.substring(auth.indexOf("public static void moveConnectors()"), auth.indexOf("static String refusal("));
        check("  a configuration Connect refuses is said in the log, with its status",
                moveHistory.contains("if (r.ok()) moved++;") && moveHistory.contains("else LOGGER.warning(") && moveHistory.contains("r.status()"));
        check("  Connect's message without the password, on one line, cut",
                KafkaAuth.refusal("{\"error_code\":400,\"message\":\"Unable to connect:\\nAccess denied, s3cretPw given\"}", "s3cretPw")
                        .equals("Unable to connect: Access denied, <password> given")
                && KafkaAuth.refusal("not json", "x").isEmpty() && KafkaAuth.refusal(null, null).isEmpty()
                && KafkaAuth.refusal("{\"message\":\"" + "a".repeat(300) + "\"}", "").length() == 203);
        check("  SiteUserGrants started after it", siteUsers > own);
        check("  the keystore's move nowhere else in the start", start.indexOf("DebeziumTls.migrateTls") == start.lastIndexOf("DebeziumTls.migrateTls")
                && !start.contains("migrateTlsAtBoot"));
        String boot = auth.substring(auth.indexOf("public static void startAtBoot(Runnable connectorsOfBefore)"), auth.indexOf("public static boolean awaitStart("));
        check("KafkaAuth's start work: the connectors of before after its own files, with the turn, the turn released and the end counted down after",
                boot.indexOf(" tend();") > 0 && boot.indexOf("connectorsOfBefore.run();") > boot.indexOf(" tend();")
                && boot.indexOf("KafkaOperation.release(turn)") > boot.indexOf("connectorsOfBefore.run();")
                && boot.indexOf("startOver.countDown();") > boot.indexOf("finally"));
        check("  a failure there does not keep the connectors of before from being looked at",
                boot.substring(0, boot.indexOf("connectorsOfBefore.run();")).contains("} catch (Throwable e) {"));
        int awaits = grants.indexOf("KafkaAuth.awaitStart("), reads = grants.indexOf("names = KafkaConnect.connectors();");
        check("SiteUserGrants reads the connectors' users after KafkaAuth's start work", awaits > 0 && reads > awaits);
        String move = tls.substring(tls.indexOf("public static void migrateTls()"), tls.indexOf("public static JSONObject keystore()"));
        check("the keystore's move: no thread of its own, no wait when Connect's service is stopped",
                !move.contains("new Thread(") && move.indexOf("\"kafka_connect\", \"status\"") > 0
                && move.indexOf("\"kafka_connect\", \"status\"") < move.indexOf("KafkaConnectAtBoot.connectorsWithTurn("));
        check("  and it waits only with the wait that starts a Connect which gives up (24/12/2026: it holds the Kafka turn)",
                !move.contains("Thread.sleep(") && !move.contains("KafkaConnect.connectors()"));
        check("KafkaAuth.awaitStart without a start work (the terminal menu): true at once", KafkaAuth.awaitStart(Duration.ZERO));

        accountChecks();

        System.out.println(failures == 0 ? "ALL OK" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    /** A connector already on a user of its own bound to Debezium's certificate (MYSQL-ACCOUNT-CERTS.md stage 4). */
    static void bindChecks() throws Exception {
        System.out.println("== 7. Bound to Debezium's certificate");
        check("bound: a connector on its own user on this machine's MySQL", ConnectorOwnUsers.bindable(ownBefore())
                && ConnectorOwnUsers.bindable(ownBefore().put("database.hostname", "localhost")));
        check("  not one on a site's user (the move's), another machine's MySQL, another class, nothing",
                !ConnectorOwnUsers.bindable(before()) && !ConnectorOwnUsers.bindable(ownBefore().put("database.hostname", "db.example.net"))
                && !ConnectorOwnUsers.bindable(ownBefore().put("connector.class", "io.debezium.connector.postgresql.PostgresConnector"))
                && !ConnectorOwnUsers.bindable(null));
        String src = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/ConnectorOwnUsers.java"));
        check("  at start, each connector either moved or bound", src.contains("if (movable(c, siteUsers)) move(n, c);\n            else if (bindable(c)) bind(n, c);"));

        world("RUNNING", "RUNNING");
        boolean bound = ConnectorOwnUsers.bind(NAME, ownBefore());
        check("a connector made before without a certificate: true", bound);
        check("  the keystore made, the user made to require Debezium's certificate before the configuration changes",
                did.indexOf("keystore") >= 0 && did.indexOf("require " + OWN + " " + BOUND) > did.indexOf("keystore") && puts.size() == 1
                && BOUND.equals(userRequires.get(OWN)));
        JSONObject after = puts.isEmpty() ? new JSONObject() : puts.get(0);
        JSONObject rest = new JSONObject(after.toString()), restBefore = ownBefore();
        for (String k : List.of("database.ssl.mode", "database.ssl.keystore", "database.ssl.keystore.password", "database.ssl.keystore.key.password",
                "database.ssl.truststore", "database.ssl.truststore.password")) {
            rest.remove(k);
            restBefore.remove(k);
        }
        check("  the configuration with Debezium's keystore, everything else as it was", givesKeystore(after) && rest.similar(restBefore));
        check("  no restart of its own (the new configuration restarts the task)", did.stream().noneMatch(d -> d.startsWith("restart ")));
        check("  said as done: the user, what it required before, the keystore, the task",
                logged(Level.INFO, "DONE", NAME, "logs in only with Debezium's certificate", OWN + "@127.0.0.1 requires it (it required NONE)",
                        "its configuration gives Debezium's keystore", "its task runs"));

        world("RUNNING", "RUNNING");
        bound = ConnectorOwnUsers.bind(NAME, withKs(ownBefore()));
        check("its configuration already with the keystore: the user made to require it, the connector restarted, nothing put",
                bound && puts.isEmpty() && did.contains("require " + OWN + " " + BOUND) && did.contains("restart " + NAME) && !did.contains("keystore")
                && did.indexOf("restart " + NAME) > did.indexOf("require " + OWN + " " + BOUND));

        world("RUNNING", "RUNNING");
        userRequires.put(OWN, BOUND);
        int logsBefore = logs.size();
        bound = ConnectorOwnUsers.bind(NAME, withKs(ownBefore()));
        check("both already so: true, nothing done, nothing said", bound && puts.isEmpty() && did.isEmpty() && logs.size() == logsBefore);

        world("RUNNING", "RUNNING");
        userRequires.put(OWN, BOUND);
        bound = ConnectorOwnUsers.bind(NAME, ownBefore());
        check("the user already requires it, the configuration not: only the configuration put", bound && puts.size() == 1
                && did.stream().noneMatch(d -> d.startsWith("require ")) && logged(Level.INFO, "DONE", "already required it"));

        world("RUNNING", "RUNNING");
        bound = ConnectorOwnUsers.bind(NAME, withKs(ownBefore()).put("database.ssl.keystore.password", "another"));
        check("a keystore's password not the one of now: the configuration put again", bound && puts.size() == 1 && givesKeystore(puts.get(0)));

        world("RUNNING", "FAILED");
        bound = ConnectorOwnUsers.bind(NAME, ownBefore());
        check("the task ran and does not run with the certificate: false, the configuration of before back, the user back to what it required",
                !bound && puts.size() == 2 && puts.get(1).similar(ownBefore()) && "REQUIRE NONE".equals(userRequires.get(OWN)));
        check("  said as a warning, with the task's state", logged(Level.WARNING, "not bound to Debezium's certificate",
                "does not run with Debezium's certificate (failed)", "put back as it was"));

        world("RUNNING", "FAILED");
        putsAccepted = 1;
        bound = ConnectorOwnUsers.bind(NAME, ownBefore());
        check("  the configuration of before not taken back: severe, said which", !bound && logged(Level.SEVERE, "NOT put back as it was (its configuration)"));

        world("RUNNING", "FAILED");
        requiresAccepted = 1;
        bound = ConnectorOwnUsers.bind(NAME, ownBefore());
        check("  the user not put back: severe, said which", !bound && logged(Level.SEVERE, "NOT put back as it was (what " + OWN + " requires)"));

        world("FAILED", "FAILED");
        bound = ConnectorOwnUsers.bind(NAME, ownBefore());
        check("a task that had failed before and still has: bound, said it was so before", bound && BOUND.equals(userRequires.get(OWN))
                && logged(Level.INFO, "DONE", "its task was failed before and is failed now, as before"));

        world("FAILED", "UNASSIGNED", "RUNNING");
        bound = ConnectorOwnUsers.bind(NAME, ownBefore());
        check("a task that had failed and runs with the certificate: said so", bound && logged(Level.INFO, "DONE", "its task, failed before, runs again"));

        world("RUNNING", "RUNNING");
        requireWorks = false;
        bound = ConnectorOwnUsers.bind(NAME, ownBefore());
        check("MySQL does not take the requirement: false, the configuration not touched, said", !bound && puts.isEmpty()
                && "REQUIRE NONE".equals(userRequires.get(OWN)) && logged(Level.WARNING, "MySQL did not take the requirement", "requires REQUIRE NONE as before"));

        world("RUNNING", "RUNNING");
        putsAccepted = 0;
        bound = ConnectorOwnUsers.bind(NAME, ownBefore());
        check("Connect does not take the configuration: false, the user back to what it required, said", !bound
                && "REQUIRE NONE".equals(userRequires.get(OWN)) && logged(Level.WARNING, "did not take the configuration with Debezium's keystore",
                "requires REQUIRE NONE again"));

        world("RUNNING", "RUNNING");
        restartWorks = false;
        bound = ConnectorOwnUsers.bind(NAME, withKs(ownBefore()));
        check("Connect does not take the restart: false, the user back, said", !bound && "REQUIRE NONE".equals(userRequires.get(OWN))
                && logged(Level.WARNING, "did not take the restart"));

        world("RUNNING", "RUNNING");
        issuerNow = null;
        bound = ConnectorOwnUsers.bind(NAME, ownBefore());
        check("the CA's subject not read: false, nothing done, said", !bound && did.isEmpty() && logged(Level.WARNING, "the subject of MySQL's CA not read"));

        world("RUNNING", "RUNNING");
        userRequires.remove(OWN);
        bound = ConnectorOwnUsers.bind(NAME, ownBefore());
        check("what the user requires not read: false, nothing done, said", !bound && did.isEmpty() && logged(Level.WARNING, "requires not read"));

        world("RUNNING", "RUNNING");
        keystoreWorks = false;
        bound = ConnectorOwnUsers.bind(NAME, ownBefore());
        check("Debezium's keystore not made: false, the user not touched, said", !bound && did.equals(List.of("keystore"))
                && logged(Level.WARNING, "Debezium's keystore not made"));
        check("no password in the log", noPasswordLogged() && logs.stream().noneMatch(r -> r.getMessage().contains(STORE_PW)));
    }

    /** A configuration given Debezium's keystore as the panel puts it. */
    static JSONObject withKs(JSONObject c) {
        return org.daemoxcp.web.handlers.kafka.DebeziumTls.withKeystore(c, ks());
    }

    /**
     * The own user checked as root over MySQL's checked socket, never by logging in with its password (19/12/2026: the
     * login went over TCP to 127.0.0.1 without checking the server's certificate, MysqlLocalTest's F17). The grants read
     * (pure), the sources, and the real MySQL of the VM when PANEL_SECRETS names the panel's secrets file (copied: the
     * test never writes the real one).
     */
    static void accountChecks() throws Exception {
        System.out.println("== 6. The own user, as root sees it");
        String db = "GRANT SELECT ON `alpha\\_db`.* TO `cdc_alpha_db_0a1b2c3d4e5f`@`127.0.0.1`";
        String rep = "GRANT RELOAD, SHOW DATABASES, REPLICATION SLAVE, REPLICATION CLIENT ON *.* TO `cdc_alpha_db_0a1b2c3d4e5f`@`127.0.0.1`";
        check("DebeziumUser's grants: ready", ConnectorOwnUsers.hasRights(List.of(rep, db), "alpha_db"));
        check("  ALL PRIVILEGES on every database: ready", ConnectorOwnUsers.hasRights(List.of("GRANT ALL PRIVILEGES ON *.* TO `x`@`127.0.0.1`"), "alpha_db"));
        check("not without REPLICATION CLIENT", !ConnectorOwnUsers.hasRights(List.of(rep.replace(", REPLICATION CLIENT", ""), db), "alpha_db"));
        check("not without REPLICATION SLAVE", !ConnectorOwnUsers.hasRights(List.of(rep.replace("REPLICATION SLAVE, ", ""), db), "alpha_db"));
        check("not with replication on one database only", !ConnectorOwnUsers.hasRights(List.of(rep.replace("*.*", "`alpha\\_db`.*"), db), "alpha_db"));
        check("not without SELECT on its database", !ConnectorOwnUsers.hasRights(List.of(rep), "alpha_db"));
        check("not with SELECT on another database", !ConnectorOwnUsers.hasRights(List.of(rep, db.replace("alpha\\_db", "bravo\\_db")), "alpha_db"));
        check("not with SELECT on the pattern of its name (_ unescaped)", !ConnectorOwnUsers.hasRights(List.of(rep, db.replace("alpha\\_db", "alpha_db")), "alpha_db"));
        check("not with a right whose name only ends in SELECT", !ConnectorOwnUsers.hasRights(List.of(rep, db.replace("SELECT", "NOSELECT")), "alpha_db"));
        check("not with nothing", !ConnectorOwnUsers.hasRights(List.of(), "alpha_db") && !ConnectorOwnUsers.hasRights(java.util.Arrays.asList((String) null), "alpha_db"));

        String src = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/ConnectorOwnUsers.java"));
        check("no login with the own user's password: no JDBC URL, no DriverManager",
                !src.contains("jdbc:mysql") && !src.contains("DriverManager") && src.contains("MysqlLocal.root("));
        String move = src.substring(src.indexOf("static boolean move("), src.indexOf("static String settledState("));
        check("  the account checked before the password file and the configuration change",
                move.indexOf("accountReady.test(user, database)") > 0 && move.indexOf("accountReady.test(user, database)") < move.indexOf("readSecret.apply(name)"));

        String secrets = System.getenv("PANEL_SECRETS");
        if (secrets == null || secrets.isEmpty() || !Files.isRegularFile(Path.of(secrets))) {
            System.out.println("  (no PANEL_SECRETS: the real MySQL is checked on the VM)");
            return;
        }
        Path config = Path.of("config");
        Files.createDirectories(config, java.nio.file.attribute.PosixFilePermissions.asFileAttribute(java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")));
        Files.copy(Path.of(secrets), config.resolve("panel-secrets.properties"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        Files.setPosixFilePermissions(config.resolve("panel-secrets.properties"), java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        String connector = "connector-own-users-test", database = "cou_test_db";
        String user = DebeziumUser.nameFor(connector, database);
        DebeziumUser.drop(user);
        try {
            JSONObject none = DebeziumUser.create(connector, database, null);
            check("the real MySQL: no user made without the CA's subject", !none.optBoolean("success") && DebeziumUser.requiredNow(user) == null);
            JSONObject made = DebeziumUser.create(connector, database, CA);
            check("the real MySQL: DebeziumUser made " + made.optString("user", made.optString("error")), made.optBoolean("success") && user.equals(made.optString("user")));
            check("  requiring Debezium's certificate of the CA (" + DebeziumUser.requiredNow(user) + ")", BOUND.equals(DebeziumUser.requiredNow(user)));
            check("  what it requires changed and put back", DebeziumUser.require(user, "REQUIRE NONE") && "REQUIRE NONE".equals(DebeziumUser.requiredNow(user))
                    && DebeziumUser.require(user, BOUND) && BOUND.equals(DebeziumUser.requiredNow(user)));
            check("  a clause not its own refused, the user as it was", !DebeziumUser.require(user, "REQUIRE NONE ACCOUNT LOCK")
                    && !DebeziumUser.require(user, "REQUIRE SUBJECT 'x' AND ISSUER '" + CA + "'") && BOUND.equals(DebeziumUser.requiredNow(user)));
            try (java.sql.Connection root = org.daemoxcp.web.db.MysqlLocal.root(org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword(), "");
                 java.sql.Statement st = root.createStatement()) {
                st.execute("DROP USER IF EXISTS `cou_not_own`@'127.0.0.1'");
                st.execute("CREATE USER `cou_not_own`@'127.0.0.1' IDENTIFIED BY 'Not-Own-Pw-4471' REQUIRE SSL");
                try {
                    boolean refused = !DebeziumUser.require("cou_not_own", "REQUIRE NONE");
                    String type = "";
                    try (java.sql.ResultSet rs = st.executeQuery("SELECT ssl_type FROM mysql.user WHERE user = 'cou_not_own' AND host = '127.0.0.1'")) {
                        if (rs.next()) type = rs.getString(1);
                    }
                    check("  a user not its own refused, as it was (" + type + "), not read either", refused && "ANY".equals(type)
                            && DebeziumUser.requiredNow("cou_not_own") == null);
                } finally {
                    st.execute("DROP USER IF EXISTS `cou_not_own`@'127.0.0.1'");
                }
            }
            check("  ready as root sees it", ConnectorOwnUsers.accountAsNeeded(user, database));
            check("  not for another database", !ConnectorOwnUsers.accountAsNeeded(user, "cou_other_db"));
            try (java.sql.Connection root = org.daemoxcp.web.db.MysqlLocal.root(org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword(), "");
                 java.sql.Statement st = root.createStatement()) {
                st.execute("REVOKE REPLICATION CLIENT ON *.* FROM `" + user + "`@'127.0.0.1'");
                check("  not without REPLICATION CLIENT", !ConnectorOwnUsers.accountAsNeeded(user, database));
                st.execute("GRANT REPLICATION CLIENT ON *.* TO `" + user + "`@'127.0.0.1'");
                st.execute("ALTER USER `" + user + "`@'127.0.0.1' ACCOUNT LOCK");
                check("  not when locked", !ConnectorOwnUsers.accountAsNeeded(user, database));
                st.execute("ALTER USER `" + user + "`@'127.0.0.1' ACCOUNT UNLOCK");
                check("  ready again once unlocked", ConnectorOwnUsers.accountAsNeeded(user, database));
            }
            check("  the user dropped", DebeziumUser.drop(user));
            check("  not once dropped", !ConnectorOwnUsers.accountAsNeeded(user, database));
        } finally {
            DebeziumUser.drop(user);
        }
    }
}
