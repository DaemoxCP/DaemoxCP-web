package org.daemoxcp.web.system;

import org.daemoxcp.web.db.DatabaseManager;
import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Properties;

/**
 * The work part (ROOT-REDUCTION.md stage 1, 29/11/2026): how it is started, its secrets file, and the Cloudflare
 * accounts moving to it.
 *
 * <ol>
 *   <li>The daemon(8) line: chroot to daemoxcp_work with only its group, a clean environment, the panel's folder,
 *       its own temporary folder, --work-part; its supervisor recognised only by its user and title.</li>
 *   <li>Its secrets file: only the data key, 0640 with its group, rewritten after every write of root's file, never
 *       the MySQL root password or the SMTP password; the work part reads it and cannot write.</li>
 *   <li>The accounts' rows as root accepts them from the work part: a row that is not an account is left out.</li>
 *   <li>The move, on real SQLite files: the rows as stored, ids kept, dates as they were; root's table dropped only
 *       when every row is there the same; sent again after an interruption, the same; a row that differs: not moved;
 *       nothing to do the second time; root never creates the table, and once moved writes nothing and asks the work
 *       part.</li>
 *   <li>In the work part every system command is refused.</li>
 * </ol>
 *
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.WorkPartTest
 */
public class WorkPartTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    /**
     * Security review 01/12/2026, F47: the work part swaps its tmp/ for a link to a folder of root's while root counts
     * the entries of another owner. First at the exact moment (WorkPart.afterLook, between the look at tmp/ and its
     * listing): the count by path as until 05/12/2026, the control, lists root's folder; WorkPart.foreignOwned lists the
     * folder it looked at. Then a thread swapping over and over: the control is led there or fails on an entry gone (the
     * start failed with it) within its rounds; foreignOwned, for as many rounds and at least as long, neither.
     */
    static void foreignOwnedRace(Path dir) throws Exception {
        System.out.println("\n== 4c. The count against a work part that swaps tmp/ for a link ==");
        var lookup = dir.getFileSystem().getUserPrincipalLookupService();
        Path vault = Files.createDirectories(dir.resolve("vault-race"));
        for (String n : List.of("a", "b", "c")) Files.setOwner(Files.writeString(vault.resolve(n), "x"), lookup.lookupPrincipalByName("nobody"));

        // 1. At the exact moment: work/ holds only tmp/ (root's, a file of root's in it); the link and the folder put
        //    aside wait in another folder, so the swap is two renames and work/ never has another name.
        Path once = Files.createDirectories(dir.resolve("wf-once")), side = Files.createDirectories(dir.resolve("wf-side"));
        Path tmp = Files.createDirectory(once.resolve("tmp"));
        Files.writeString(tmp.resolve("lib.so"), "x");
        Path sideLink = Files.createSymbolicLink(side.resolve("tmp-link"), vault), sideReal = side.resolve("tmp-real");
        java.util.concurrent.atomic.AtomicInteger swaps = new java.util.concurrent.atomic.AtomicInteger();
        Runnable swap = () -> {
            try {
                Files.move(tmp, sideReal, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                Files.move(sideLink, tmp, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                swaps.incrementAndGet();
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        };
        int control;
        try {
            control = countByPath(once, "root", swap);
        } finally {
            Files.move(tmp, sideLink, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            Files.move(sideReal, tmp, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        }
        check("control: swapped between the look and the listing, the count by path lists root's folder (" + control
                + " of nobody's, " + swaps.get() + " swap)", control == 3 && swaps.get() == 1);
        WorkPart.afterLook = swap;
        int counted;
        try {
            counted = WorkPart.foreignOwned(once, "root");
        } finally {
            WorkPart.afterLook = () -> { };
            if (Files.isSymbolicLink(tmp)) {
                Files.move(tmp, sideLink, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                Files.move(sideReal, tmp, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            }
        }
        check("foreignOwned, swapped at the same moment: lists the folder it looked at, root's folder never (" + counted + ", "
                + swaps.get() + " swaps in all)", counted == 0 && swaps.get() == 2);

        // 2. A thread swapping over and over, as the work part would.
        Path work = Files.createDirectories(dir.resolve("wf-race"));
        Path real = Files.createDirectory(work.resolve("tmp.real")), link = Files.createSymbolicLink(work.resolve("tmp.link"), vault);
        Files.writeString(real.resolve("lib.so"), "x");
        Path at = work.resolve("tmp");
        java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean();
        Thread swapper = new Thread(() -> {
            while (!stop.get()) {
                try {
                    Files.move(real, at, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                    Files.move(at, real, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                    Files.move(link, at, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                    Files.move(at, link, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                } catch (java.io.IOException e) {
                    // Never: only this thread renames.
                }
            }
        });
        swapper.start();
        try {
            int controlRounds = 0, led = 0, gone = 0;
            long start = System.nanoTime();
            while (led + gone < 100 && controlRounds < 200_000 && System.nanoTime() - start < 60_000_000_000L) {
                controlRounds++;
                try {
                    if (countByPath(work, "root", () -> { }) > 0) led++;
                } catch (java.io.IOException e) {
                    gone++;
                }
            }
            long controlMs = (System.nanoTime() - start) / 1_000_000;
            check("control: the count by path, " + controlRounds + " rounds (" + controlMs + " ms), led into root's folder " + led
                    + " times, failed on an entry gone " + gone + " times", led + gone > 0);
            int rounds = 0, wrong = 0, failures = 0;
            String firstFailure = null;
            long least = Math.max(controlMs, 10_000) * 1_000_000L;
            start = System.nanoTime();
            while (rounds < Math.max(controlRounds, 2000) || System.nanoTime() - start < least) {
                rounds++;
                try {
                    if (WorkPart.foreignOwned(work, "root") != 0) wrong++;
                } catch (java.io.IOException e) {
                    failures++;
                    if (firstFailure == null) firstFailure = e.getMessage();
                }
            }
            check("foreignOwned, " + rounds + " rounds in " + (System.nanoTime() - start) / 1_000_000 + " ms: never led into root's folder ("
                    + wrong + "), never failing on an entry gone (" + failures + (firstFailure == null ? "" : ", " + firstFailure) + ")",
                    wrong == 0 && failures == 0);
        } finally {
            stop.set(true);
            swapper.join(30_000);
        }
        check("  and, still, the entries of nobody's in root's folder are counted when it is the folder asked ("
                + WorkPart.foreignOwned(vault, "root") + ")", WorkPart.foreignOwned(vault, "root") == 3);
    }

    /**
     * The count as it was until 05/12/2026: by path, a folder listed by its path after a look that does not follow links;
     * {@code betweenLookAndList} where a swap would act.
     */
    static int countByPath(Path dir, String owner, Runnable betweenLookAndList) throws java.io.IOException {
        int n = 0;
        try (java.nio.file.DirectoryStream<Path> all = Files.newDirectoryStream(dir)) {
            for (Path f : all) {
                if (!owner.equals(Files.getOwner(f, java.nio.file.LinkOption.NOFOLLOW_LINKS).getName())) n++;
                if (Files.isDirectory(f, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    betweenLookAndList.run();
                    try (java.nio.file.DirectoryStream<Path> inner = Files.newDirectoryStream(f)) {
                        for (Path g : inner) if (!owner.equals(Files.getOwner(g, java.nio.file.LinkOption.NOFOLLOW_LINKS).getName())) n++;
                    }
                }
            }
        }
        return n;
    }

    static final String TOKEN_A = "abcdefghijklmnopqrstuvwxyz012345";
    static final String TOKEN_B = "ZYXWVUTSRQPONMLKJIHGFEDCBA_98765";

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("work-part-test");

        System.out.println("== 1. The daemon(8) line ==");
        Path before = WorkPart.panelDir;
        WorkPart.panelDir = Path.of("/home/panel");
        List<String> cmd = WorkPart.command("/usr/local/openjdk25/bin/java", "/home/panel/daemoxcp-web.jar");
        WorkPart.panelDir = before;
        String line = String.join(" ", cmd);
        check("chroot to daemoxcp_work, its group only", line.startsWith("/usr/sbin/chroot -u daemoxcp_work -g daemoxcp_work -G daemoxcp_work / "));
        check("a clean environment, then the panel's folder", line.contains("/usr/bin/env -i -C /home/panel HOME=/nonexistent USER=daemoxcp_work"));
        check("its own temporary folder, never /tmp", line.contains("-Djava.io.tmpdir=/home/panel/work/tmp"));
        check("--work-part, never --web-part, never the separation's switch", cmd.get(cmd.size() - 1).equals("--work-part")
                && !line.contains("--web-part") && !line.contains("-Ddaemoxcp.web.separation"));
        check("daemon(8) with its title and pid files", line.contains("-t daemoxcp-web-work ") && line.contains("work-supervisor.pid"));
        check("its supervisor: its user and title only", WorkPart.recognisedSupervisor(42, "daemoxcp_work", "daemon: daemoxcp-web-work[43] (daemon)") == 42
                && WorkPart.recognisedSupervisor(42, "root", "daemon: daemoxcp-web-work[43]") == -1
                && WorkPart.recognisedSupervisor(42, "daemoxcp_work", "daemon: daemoxcp-web-part[43]") == -1);
        check("the work routes: Cloudflare, the eleven of the database pages (a user's site since MYSQL-ACCOUNT-CERTS.md, its password seen since 29/12/2026), the ten of SQL import"
                        + " and export, the fifteen of the sites' pages (SITES-OUT-OF-ROOT.md stage 6c), the file manager (stage 6d), the FTP users ("
                        + WorkPart.ROUTES.size() + ")",
                WorkPart.ROUTES.size() == 42 && WorkPart.ROUTES.contains("/cloudflare_api") && WorkPart.ROUTES.contains("/delete_mysql_user")
                && WorkPart.ROUTES.contains("/mysql_user_site") && WorkPart.ROUTES.contains("/mysql_user_password")
                && WorkPart.ROUTES.contains("/files_api")
                && WorkPart.ROUTES.contains("/api/sql/import/start") && WorkPart.ROUTES.containsAll(java.util.Set.of("/api/vhost_caching",
                        "/get_vhosts", "/api/vhost_key", "/api/nginx_health", "/api/vhost_users", "/api/vhost_certificate",
                        "/insert_vhost", "/modify_virtualhost", "/delete_vhost", "/api/ftp"))
                && !WorkPart.ROUTES.contains("/system_api") && !WorkPart.ROUTES.contains("/api/website_backups/create"));

        check("the Kafka page split by action: Connect's API, topics, presets, MySQL lists, the connectors' deletion, the snapshot's"
                + " phase, the orphan topics there; services, settings, migrations, the full reset, the snapshots' disk, MySQL's TLS here ("
                + WorkPart.KAFKA_ACTIONS.size() + ")",
                WorkPart.SPLIT_ROUTES.get("/kafka_api") == WorkPart.KAFKA_ACTIONS && WorkPart.KAFKA_ACTIONS.size() == 21
                && WorkPart.KAFKA_ACTIONS.containsAll(java.util.Set.of("resume_connector", "copy_connector_again", "create_topic", "save_preset", "get_mysql_users",
                        "delete_connector", "cleanup_failed_connectors", "snapshot_phase", "orphan_topics", "orphan_topics_delete"))
                && java.util.Collections.disjoint(WorkPart.KAFKA_ACTIONS, java.util.Set.of("start", "stop", "kafka_uninstall",
                        "update_broker_config", "migration_start", "set_mysql_ssl_options", "stream_start", "clear_logs", "repair",
                        "kafka_job_status", "snapshot_progress")));
        // Stage 3: the MySQL page's reads (and a process ended) there; what writes my.cnf, restarts MySQL, opens pf or
        // touches the slow log as mysql here, and the list of my.cnf's copies, whose folder is root's only (until
        // 06/12/2026 it was there, refused the folder: the page showed no copy). Its GETs name their action in the query.
        check("the MySQL page split by action: its reads and KILL there, my.cnf's writes and copies, restarts, pf and the slow log here ("
                + WorkPart.MYSQL_CONFIG_ACTIONS.size() + ")",
                WorkPart.SPLIT_ROUTES.get("/mysql_config_api") == WorkPart.MYSQL_CONFIG_ACTIONS && WorkPart.MYSQL_CONFIG_ACTIONS.size() == 10
                && WorkPart.MYSQL_CONFIG_ACTIONS.containsAll(java.util.Set.of("info", "variables", "processlist", "security_check", "get_mycnf",
                        "kill_processes", "validate_mycnf"))
                && java.util.Collections.disjoint(WorkPart.MYSQL_CONFIG_ACTIONS, java.util.Set.of("restart", "reload", "save_params", "save_mycnf",
                        "set_remote_access", "add_remote_client", "remove_remote_client", "fix_kafka", "clear_slow_log", "restore_backup",
                        "slow_log", "remote_clients", "backups"))
                && WorkPart.servesAction("/mysql_config_api", "info", null) && !WorkPart.servesAction("/mysql_config_api", "restart", null)
                && !WorkPart.servesAction("/mysql_config_api", "kafka_job_status", "work-1"));
        check("a GET's action from its query: one action of the page's shape, or none",
                "info".equals(WorkPart.queryAction("action=info")) && "status".equals(WorkPart.queryAction("x=1&action=status&lines=5"))
                && WorkPart.queryAction("action=info&action=restart") == null && WorkPart.queryAction("action=Info") == null
                && WorkPart.queryAction("action=") == null && WorkPart.queryAction(null) == null
                && WorkPart.queryAction("action=info%26action%3Drestart") == null && WorkPart.queryAction("xaction=info") == null);
        // Stage 4b: a job's state goes where the job runs, by its id; the stream's creations are handed over by root.
        check("a job's state: the work part's jobs (work-...) there, root's here, no id here",
                WorkPart.servesAction("/kafka_api", "kafka_job_status", "work-kafka-delete-1764460000000")
                && !WorkPart.servesAction("/kafka_api", "kafka_job_status", "kafka-migration-1764460000000")
                && !WorkPart.servesAction("/kafka_api", "kafka_job_status", null)
                && !WorkPart.servesAction("/kafka_api", "kafka_job_status", "work-" + "x".repeat(300))
                && !WorkPart.servesAction("/system_api", "kafka_job_status", "work-1")
                && WorkPart.servesAction("/kafka_api", "delete_connector", null) && !WorkPart.servesAction("/kafka_api", "kafka_uninstall", null));
        check("the Kafka stream: root's route, its creations served in the work part, the full reset never",
                WorkPart.STREAM_ROUTES.equals(java.util.Set.of("/kafka_sse")) && !WorkPart.ROUTES.contains("/kafka_sse")
                && org.daemoxcp.web.webserver.Routes.workRoutes().containsKey("/kafka_sse")
                && org.daemoxcp.web.handlers.kafka.KafkaEventStream.WORK_PART_ACTIONS.equals(java.util.Set.of("createConnector", "createFromPreset")));
        check("the work part's Kafka login: a password exactly when its client file says SASL_PLAINTEXT",
                KafkaAuth.clientUsesPassword("security.protocol=SASL_PLAINTEXT\nsasl.mechanism=PLAIN\n")
                && !KafkaAuth.clientUsesPassword("security.protocol=PLAINTEXT\n") && !KafkaAuth.clientUsesPassword(null)
                && !KafkaAuth.clientUsesPassword("# security.protocol=SASL_PLAINTEXT is not on\nsecurity.protocol=PLAINTEXT\n"));
        String offsets = "[\"mysql-db-connector-17\",{\"server\":\"db\"}]\t{\"snapshot\":\"true\"}\n"
                + "[\"mysql-db-connector-1\",{\"server\":\"db\"}]\t{\"file\":\"binlog.000003\"}\n"
                + "[\"mysql-db-connector-17\",{\"server\":\"db\"}]\t{\"file\":\"binlog.000004\"}\nProcessed a total of 3 messages";
        check("a connector's last offset: the last record whose key names it, never another whose name starts the same",
                KafkaConnect.lastRecordNaming(offsets, "mysql-db-connector-1").contains("binlog.000003")
                && KafkaConnect.lastRecordNaming(offsets, "mysql-db-connector-17").contains("binlog.000004")
                && KafkaConnect.lastRecordNaming(offsets, "other").isEmpty());
        // No shell left where a connector is created, followed or deleted (they run in the work part, which has none).
        String kafkaDir = "src/main/java/org/daemoxcp/web/handlers/kafka/";
        if (Files.isDirectory(Path.of(kafkaDir))) {
            String creation = Files.readString(Path.of(kafkaDir + "ConnectorCreation.java"));
            String connectors = Files.readString(Path.of(kafkaDir + "KafkaConnectors.java"));
            String api = Files.readString(Path.of(kafkaDir + "KafkaApi.java"));
            // The deletion is the last of KafkaApi's methods since its shell runners went (06/12/2026, PAGES-SHAPE.md).
            String deletion = api.substring(api.indexOf("static JSONObject deleteConnectorWithTopics"));
            // Kafka's maintenance in the classes of its parts since CLASS-SPLIT.md stage 4d: the snapshot's phase, the
            // orphan topics and the progress in KafkaSnapshots.
            String m = "";
            for (String part : List.of("KafkaMaintenance", "KafkaSnapshots", "KafkaMigrationChecks", "KafkaMigration", "KafkaUpgrade", "KafkaRemoval"))
                m += Files.readString(Path.of(kafkaDir + part + ".java"));
            String snapshots = Files.readString(Path.of(kafkaDir + "KafkaSnapshots.java"));
            // The work part's three: the phase, the orphans' list and their deletion (06/12/2026 in the pages' shape).
            String maintenance = snapshots.substring(snapshots.indexOf("static JSONObject actionSnapshotPhase"));
            check("no shell where a connector is created, followed or deleted (ConnectorCreation, KafkaConnectors, the deletion)",
                    !creation.contains("executeCommand") && !creation.contains("\"sh\"") && !connectors.contains("executeCommand")
                    && !deletion.contains("executeCommand"));
            check("no shell around Kafka's tools in the maintenance actions (the snapshot's phase, the orphan topics, the progress)",
                    !maintenance.contains("consumerArgs()") && !maintenance.contains("cliArgs()") && !maintenance.contains("kafka-topics.sh")
                    && !maintenance.contains("executeCommand") && !m.contains("shellQuote"));
            String tls = Files.readString(Path.of(kafkaDir + "DebeziumTls.java"));
            check("Debezium's keystore password never on openssl's or keytool's command line (ps shows it to every user)",
                    !tls.contains("\"pass:\"") && !tls.contains("\"-storepass\",") && !tls.contains("\"-srcstorepass\",")
                    && !tls.contains("\"-deststorepass\",") && tls.contains("\"-storepass:file\"") && tls.contains("\"file:\""));
            check("Debezium's keystore leaves the rights of MySQL's folder to MysqlSslDir (no chmod of its own, secured first)",
                    !tls.contains("\"o-rwx\"") && tls.contains("MysqlSslDir.secureQuietly()"));
            String mca = Files.readString(Path.of("src/main/java/org/daemoxcp/web/handlers/mysql/MysqlConfigApi.java"));
            String info = mca.substring(mca.indexOf("private void getMysqlInfo"), mca.indexOf("private void checkKafkaParams"));
            String conn = mca.substring(mca.indexOf("private Connection getMysqlConnection"));
            check("the MySQL page's reads run nothing and need no panel configuration (no service command, the password from"
                    + " the secrets file), and its error says nothing of the server's",
                    !info.contains("\"service\"") && !info.contains("ProcessBuilder") && !conn.substring(0, conn.indexOf("\n    }")).contains("get_data_config")
                    && !mca.contains("Internal Server Error: \" + e.getMessage()"));
            check("KafkaApi's dead root work is gone (rc.d script, service start and stop, its own root connection)",
                    !api.contains("fixKafkaConnectRcScript") && !api.contains("private boolean startService") && !api.contains("getRootSslConnection") && !api.contains("getLocalRootConnection"));
        }

        System.out.println("\n== 1b. The mysql client's command lines (MysqlClient) ==");
        List<String> imp = MysqlClient.importInto("--defaults-extra-file=/tmp/x/client.cnf", "user_ab1", "db_ab1");
        check("the import: the absolute program, the option file first, no shell, the names as arguments",
                imp.get(0).equals("/usr/local/bin/mysql") && imp.get(1).startsWith("--defaults-extra-file=") && !String.join(" ", imp).contains("sh -c")
                && imp.get(imp.size() - 1).equals("db_ab1") && imp.contains("user_ab1") && imp.contains("--ssl-mode=VERIFY_CA"));
        boolean allRefused = true;
        for (String[] bad : new String[][]{{"u'x", "db"}, {"user", "db; DROP"}, {"user", "db`x"}, {"", "db"}, {"user", "-e"}}) {
            try { MysqlClient.importInto("--defaults-extra-file=/tmp/x", bad[0], bad[1]); allRefused = false; }
            catch (IllegalArgumentException e) { /* refused */ }
        }
        check("a user or database not of MySQL's shape: refused before any command", allRefused);
        List<String> size = MysqlClient.size("--defaults-extra-file=/tmp/x", "user_ab1", "db_ab1");
        check("the size query names the database checked", size.get(size.size() - 1).endsWith("table_schema = 'db_ab1'"));
        Path sqlFile = Files.writeString(dir.resolve("r.sql"), "CREATE TABLE t (a INT);\nDELIMITER ;;\n");
        Path plain = Files.writeString(dir.resolve("p.sql"), "CREATE TABLE t (a INT);\n-- DELIMITER in a comment\n");
        check("DELIMITER found at a line's start only", MysqlClient.hasDelimiterLine(sqlFile) && !MysqlClient.hasDelimiterLine(plain));

        System.out.println("\n== 1c. The root operations' socket, once the work part's group exists ==");
        // A clean install's first start (12/12/2026): the socket was opened before the work part's user and group were made,
        // refused ("could not be opened: null"), and the work part ran without root operations until a restart.
        String start = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/WorkPart.java"));
        int body = start.indexOf("private static String startOrReason()");
        int prepare = start.indexOf("prepareOrReason();", body), opens = start.indexOf("WorkOps.open();", body), launches = start.indexOf("launch();", body);
        check("the work part's start: its user and group, then the root operations' socket, then its process",
                body > 0 && prepare > body && opens > prepare && launches > opens && start.contains("if (why == null) why = WorkOps.open();"));
        String rootStart = Files.readString(Path.of("src/main/java/org/daemoxcp/web/RootPartStart.java"));
        check("  and the panel's start no longer opens it before (one place opens it)", !rootStart.contains("WorkOps.open()")
                && start.split("WorkOps\\.open\\(\\)", -1).length == 2);

        System.out.println("\n== 1d. The folder of its log, made when it is missing ==");
        // A clean clone started from the menu before the PHP jails' install: no /var/db/daemoxcp-web, and the
        // work part was not available (12/12/2026).
        if (!"root".equals(System.getProperty("user.name"))) System.out.println("  (SKIPPED: as root only)");
        else {
            Path base = Files.createTempDirectory("work-data");
            // A new folder takes the group of the one above (FreeBSD): another group above shows that the owners are set,
            // not inherited; the test's own umask (022) would hide a mode left to it, the panel's (077) would not.
            Files.getFileAttributeView(base, java.nio.file.attribute.PosixFileAttributeView.class)
                    .setGroup(base.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByGroupName("nobody"));
            Path data = base.resolve("db").resolve("daemoxcp-web");
            WorkPart.changed.clear();
            String made = WorkPart.dataFolder(data);
            java.nio.file.attribute.PosixFileAttributes a = Files.readAttributes(data, java.nio.file.attribute.PosixFileAttributes.class);
            check("missing: made, root's and 0755 whatever the folder above (group nobody), so that the work part's user reaches its log (" + made + ", "
                    + a.owner().getName() + ":" + a.group().getName() + " " + java.nio.file.attribute.PosixFilePermissions.toString(a.permissions()) + ")",
                    made == null && a.owner().getName().equals("root") && a.group().getName().equals("wheel")
                    && java.nio.file.attribute.PosixFilePermissions.toString(a.permissions()).equals("rwxr-xr-x") && WorkPart.changed.contains(data + " created"));
            Files.setPosixFilePermissions(data, java.nio.file.attribute.PosixFilePermissions.fromString("rwx--x--x"));
            WorkPart.changed.clear();
            check("  there already: left as it is", WorkPart.dataFolder(data) == null && WorkPart.changed.isEmpty()
                    && java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(data)).equals("rwx--x--x"));
            Path link = Files.createSymbolicLink(base.resolve("link"), data);
            Path file = Files.writeString(base.resolve("file"), "x");
            check("  a link or a file in its place: refused, nothing made", WorkPart.dataFolder(link) != null && WorkPart.dataFolder(file) != null
                    && Files.isSymbolicLink(link) && Files.isRegularFile(file));
            String start2 = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/WorkPart.java"));
            int files = start2.indexOf("static String prepareFiles()");
            int folder = start2.indexOf("dataFolder(log.getParent())", files), logMade = start2.indexOf("Files.createFile(log)", files);
            check("  the work part's start makes it before its log", files > 0 && folder > files && logMade > folder);
        }

        System.out.println("\n== 1e. The panel update's hand-off folder (ONE-CLICK-UPDATE.md stage 2) ==");
        boolean workUser;
        try {
            java.nio.file.FileSystems.getDefault().getUserPrincipalLookupService().lookupPrincipalByName(WorkPart.USER);
            workUser = true;
        } catch (java.io.IOException e) {
            workUser = false;
        }
        if (!"root".equals(System.getProperty("user.name")) || !workUser) System.out.println("  (SKIPPED: as root, with the user " + WorkPart.USER + ")");
        else {
            Path base = Files.createTempDirectory("work-handoff");
            Path handoff = base.resolve("update-files");
            WorkPart.changed.clear();
            WorkPart.prepareHandoff(handoff);
            java.nio.file.attribute.PosixFileAttributes a = Files.readAttributes(handoff, java.nio.file.attribute.PosixFileAttributes.class,
                    java.nio.file.LinkOption.NOFOLLOW_LINKS);
            String said = a.owner().getName() + ":" + a.group().getName() + " " + java.nio.file.attribute.PosixFilePermissions.toString(a.permissions());
            check("missing: made, the work part's alone (" + said + "), nothing to say on the page",
                    said.equals(WorkPart.USER + ":" + WorkPart.GROUP + " rwx------") && WorkPart.handoffProblem() == null
                    && WorkPart.changed.contains(handoff + " created"));
            Files.setPosixFilePermissions(handoff, java.nio.file.attribute.PosixFilePermissions.fromString("rwxrwxrwx"));
            Files.setOwner(handoff, base.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName("nobody"));
            Path inside = Files.writeString(handoff.resolve("daemoxcp-web.jar"), "x");
            WorkPart.prepareHandoff(handoff);
            a = Files.readAttributes(handoff, java.nio.file.attribute.PosixFileAttributes.class, java.nio.file.LinkOption.NOFOLLOW_LINKS);
            check("  another owner, open to all: given back, 0700; what is inside left as it is (root never enters it)",
                    a.owner().getName().equals(WorkPart.USER) && java.nio.file.attribute.PosixFilePermissions.toString(a.permissions()).equals("rwx------")
                    && Files.getOwner(inside).getName().equals("root") && WorkPart.handoffProblem() == null);
            Path elsewhere = Files.createDirectory(base.resolve("elsewhere"));
            Files.delete(inside);
            Files.delete(handoff);
            Files.createSymbolicLink(handoff, elsewhere);
            WorkPart.prepareHandoff(handoff);
            check("  a link in its place: refused, said (" + WorkPart.handoffProblem() + "), the folder it points to untouched",
                    WorkPart.handoffProblem() != null && WorkPart.handoffProblem().contains("symbolic link")
                    && Files.getOwner(elsewhere).getName().equals("root") && Files.isSymbolicLink(handoff));
            Files.delete(handoff);
            Files.writeString(handoff, "x");
            WorkPart.prepareHandoff(handoff);
            check("  a file in its place: refused, said", WorkPart.handoffProblem() != null && Files.isRegularFile(handoff, java.nio.file.LinkOption.NOFOLLOW_LINKS));
            Files.delete(handoff);
            WorkPart.prepareHandoff(handoff);
            check("  made again: the problem gone", WorkPart.handoffProblem() == null && Files.isDirectory(handoff));
            String source = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/WorkPart.java"));
            int prepared = source.indexOf("static String prepareFiles()");
            int logSet = source.indexOf("set(log, USER, \"wheel\", \"rw-------\");", prepared);
            int handed = source.indexOf("prepareHandoff(ReleaseDownload.folder());", prepared);
            check("  the work part's every start prepares it, after its log, never as a reason not to start",
                    prepared > 0 && logSet > prepared && handed > logSet && source.indexOf("return prepareHandoff") < 0);
            try (var walk = Files.walk(base)) {
                for (Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
            }
        }

        System.out.println("\n== 2. Its secrets file ==");
        Class<?> ps = org.daemoxcp.web.security.PanelSecrets.class;
        Field fDir = ps.getDeclaredField("dir"), fWork = ps.getDeclaredField("workDir");
        fDir.setAccessible(true); fWork.setAccessible(true);
        Object dirBefore = fDir.get(null), workBefore = fWork.get(null);
        Path config = Files.createDirectories(dir.resolve("config")), workConfig = Files.createDirectories(dir.resolve("work-config"));
        fDir.set(null, config);
        fWork.set(null, workConfig);
        java.lang.reflect.Method reset = ps.getDeclaredMethod("reset");
        reset.setAccessible(true);
        reset.invoke(null);
        String group = Files.readAttributes(dir, java.nio.file.attribute.PosixFileAttributes.class).group().getName();
        try {
            org.daemoxcp.web.security.PanelSecrets.set(org.daemoxcp.web.security.PanelSecrets.MYSQL_ROOT_PASSWORD, "mysql-root-secret");
            check("written", org.daemoxcp.web.security.PanelSecrets.writeWorkPartFile(group) == null);
            Path wf = workConfig.resolve(org.daemoxcp.web.security.PanelSecrets.WORK_FILE);
            Properties p = new Properties();
            try (var r = Files.newBufferedReader(wf)) { p.load(r); }
            check("the data key and, since stage 2, the MySQL root password; nothing else (" + p.stringPropertyNames() + ")",
                    p.stringPropertyNames().equals(java.util.Set.of("data_key", "mysql_root_password")));
            check("0640, the work part's group", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(wf)).equals("rw-r-----"));
            org.daemoxcp.web.security.PanelSecrets.set(org.daemoxcp.web.security.PanelSecrets.SMTP_PASSWORD, "smtp-secret");
            String text = Files.readString(wf);
            check("rewritten after a write of root's file: never the SMTP password", text.contains("mysql-root-secret")
                    && !text.contains("smtp-secret") && text.contains("data_key"));
        } finally {
            fDir.set(null, dirBefore);
            fWork.set(null, workBefore);
            reset.invoke(null);
        }

        System.out.println("\n== 3. The rows the move accepts ==");
        JSONObject good = row(1, "Main", "owner@example.net", TOKEN_A, "2026-11-29 10:00:00", "2026-11-28 09:00:00");
        check("an account", WorkCloudflare.validRow(good));
        check("  encrypted token (v1:)", WorkCloudflare.validRow(row(2, "x", "", "v1:" + "QUJD".repeat(10), "", "")));
        check("an id that is not a number", !WorkCloudflare.validRow(new JSONObject(good.toString()).put("id", "1")));
        check("an id of 0", !WorkCloudflare.validRow(new JSONObject(good.toString()).put("id", 0)));
        check("a token with a quote", !WorkCloudflare.validRow(new JSONObject(good.toString()).put("api_token", TOKEN_A + "'")));
        check("a label with a line break", !WorkCloudflare.validRow(new JSONObject(good.toString()).put("label", "a\nb")));
        check("a date that is not one", !WorkCloudflare.validRow(new JSONObject(good.toString()).put("created_at", "now()")));

        System.out.println("\n== 4. The move, on real databases ==");
        DatabaseManager root = new DatabaseManager("jdbc:sqlite:" + dir.resolve("root.db"));
        root.ownsCloudflare = false;
        DatabaseManager work = new DatabaseManager("jdbc:sqlite:" + dir.resolve("work.db"));
        DatabaseManager mainBefore = org.daemoxcp.web.Main.dbManager;
        org.daemoxcp.web.Main.dbManager = work;
        try {
            root.ensureCloudflareTable();
            check("root never creates the table", root.listCloudflareAccounts().isEmpty() && !root.cloudflareTableHere()
                    && root.addCloudflareAccount("x", "", TOKEN_A) == -1);
            try (Connection c = root.get_connection(); Statement st = c.createStatement()) {
                // An older panel's table: the schema of database.java before 29/11, without columns added later.
                st.executeUpdate("CREATE TABLE cf_accounts (id INTEGER PRIMARY KEY AUTOINCREMENT, label TEXT NOT NULL,"
                        + " email TEXT DEFAULT '', api_token TEXT NOT NULL, verified_at DATETIME)");
                st.executeUpdate("INSERT INTO cf_accounts (id, label, email, api_token, verified_at) VALUES"
                        + " (3, 'Main', 'owner@example.net', '" + TOKEN_A + "', '2026-11-29 10:00:00'), (7, 'Second', '', '" + TOKEN_B + "', NULL)");
            }
            root = new DatabaseManager("jdbc:sqlite:" + dir.resolve("root.db"));
            root.ownsCloudflare = false;
            check("before the move root reads its own table (" + root.listCloudflareAccounts().size() + ")",
                    root.listCloudflareAccounts().size() == 2);
            check("  at a start with the table still here, the move is not taken for done (WorkPart.useWorkPartTables)", !movedAtStart(root));
            String r = WorkCloudflare.moveIfHere(root, a -> {
                try { return WorkCloudflare.importRows(a); } catch (Exception e) { return null; }
            });
            check("moved (" + r + ")", r != null && r.startsWith("DONE: cf_accounts moved") && r.contains("(2 rows)"));
            check("  root's table dropped", !root.cloudflareTableHere());
            List<DatabaseManager.CloudflareAccount> w = work.listCloudflareAccounts();
            check("  the work part has them, ids kept, dates as they were", w.size() == 2 && w.get(0).id == 3 && w.get(1).id == 7
                    && "2026-11-29 10:00:00".equals(w.get(0).verifiedAt) && w.get(1).verifiedAt == null
                    && TOKEN_B.equals(w.get(1).apiToken) && "owner@example.net".equals(w.get(0).email));
            check("nothing to do the second time", WorkCloudflare.moveIfHere(root, a -> null) == null);
            check("at the next start, the table gone from root's database: the move taken for done (WorkPart.useWorkPartTables)", movedAtStart(root));
            DatabaseManager.cloudflareMoved = true;
            check("once moved, root reads no account at all: whatever needs Cloudflare asks the work part (SITES-OUT-OF-ROOT.md 6b)",
                    root.listCloudflareAccounts().isEmpty() && root.getCloudflareAccount(7) == null && root.getCloudflareAccount(3) == null);
            check("  and writes nothing itself", root.addCloudflareAccount("x", "", TOKEN_A) == -1 && !root.updateCloudflareAccount(3, "y", "", null)
                    && !root.deleteCloudflareAccount(3) && work.listCloudflareAccounts().size() == 2);
            check("  nor creates its table again", !root.cloudflareTableHere());
            // A table here again (written by hand, an older jar) while the work part has the accounts: root still writes
            // nothing in it, and reads the work part's.
            try (Statement st = root.get_connection().createStatement()) {
                st.executeUpdate("CREATE TABLE cf_accounts (id INTEGER PRIMARY KEY AUTOINCREMENT, label TEXT, email TEXT,"
                        + " api_token TEXT, verified_at DATETIME, created_at DATETIME)");
                st.executeUpdate("INSERT INTO cf_accounts (id, label, email, api_token) VALUES (50, 'Stale', '', '" + TOKEN_A + "')");
            }
            boolean none = root.addCloudflareAccount("x", "", TOKEN_A) == -1 && !root.updateCloudflareAccount(50, "y", "", null)
                    && !root.deleteCloudflareAccount(50);
            int left;
            try (Statement st = root.get_connection().createStatement(); java.sql.ResultSet rs = st.executeQuery(
                    "SELECT count(*) || label FROM cf_accounts")) { rs.next(); left = rs.getString(1).equals("1Stale") ? 1 : 0; }
            check("  with a table here again: still nothing written in it, nothing read from it", none && left == 1
                    && root.listCloudflareAccounts().isEmpty() && root.getCloudflareAccount(50) == null);
            try (Statement st = root.get_connection().createStatement()) { st.executeUpdate("DROP TABLE cf_accounts"); }
            DatabaseManager.cloudflareMoved = false;

            // An interruption: the work part wrote the rows, root did not drop its table. Sent again: the same, dropped.
            try (Statement st = root.get_connection().createStatement()) {
                st.executeUpdate("CREATE TABLE cf_accounts (id INTEGER PRIMARY KEY AUTOINCREMENT, label TEXT, email TEXT,"
                        + " api_token TEXT, verified_at DATETIME, created_at DATETIME)");
                st.executeUpdate("INSERT INTO cf_accounts (id, label, email, api_token, verified_at) VALUES"
                        + " (3, 'Main', 'owner@example.net', '" + TOKEN_A + "', '2026-11-29 10:00:00')");
            }
            r = WorkCloudflare.moveIfHere(root, a -> {
                try { return WorkCloudflare.importRows(a); } catch (Exception e) { return null; }
            });
            check("sent again after an interruption: the same rows, dropped (" + r + ")", r != null && r.startsWith("DONE: cf_accounts") && r.contains("(1 row)")
                    && !root.cloudflareTableHere() && work.listCloudflareAccounts().size() == 2);

            // A row that differs in the work part: not moved, root keeps its table.
            try (Statement st = root.get_connection().createStatement()) {
                st.executeUpdate("CREATE TABLE cf_accounts (id INTEGER PRIMARY KEY AUTOINCREMENT, label TEXT, email TEXT,"
                        + " api_token TEXT, verified_at DATETIME, created_at DATETIME)");
                st.executeUpdate("INSERT INTO cf_accounts (id, label, email, api_token) VALUES (3, 'Renamed', '', '" + TOKEN_A + "')");
            }
            r = WorkCloudflare.moveIfHere(root, a -> {
                try { return WorkCloudflare.importRows(a); } catch (Exception e) { return null; }
            });
            check("a row that differs there: NOT moved, kept here (" + r + ")", r != null && r.startsWith("NOT moved") && root.cloudflareTableHere());
            check("the work part did not answer: NOT moved, kept here", WorkCloudflare.moveIfHere(root, a -> null).startsWith("NOT moved")
                    && root.cloudflareTableHere());
            JSONObject refused = null;
            try {
                WorkCloudflare.importRows(new JSONObject().put("rows", new JSONArray().put(row(9, "x", "", "bad'token", "", ""))));
            } catch (Exception e) {
                refused = new JSONObject();
            }
            check("the work part refuses a row that is not an account, and writes none", refused != null && work.getCloudflareAccount(9) == null);
            boolean accountsKept = false;
            try {
                WorkTables.rows(new JSONObject().put("table", "cf_accounts"));
            } catch (IllegalArgumentException e) {
                accountsKept = true;
            }
            check("the internal call \"rows\" never gives root the Cloudflare accounts (stage 6b): refused", accountsKept);
        } finally {
            org.daemoxcp.web.Main.dbManager = mainBefore;
            DatabaseManager.cloudflareMoved = false;
        }

        System.out.println("\n== 4c. mysql_users, as stage 2 moves it ==");
        DatabaseManager root2 = new DatabaseManager("jdbc:sqlite:" + dir.resolve("root2.db"));
        root2.ownsCloudflare = false;
        root2.ownsMysqlUsers = false;
        DatabaseManager work2 = new DatabaseManager("jdbc:sqlite:" + dir.resolve("work2.db"));
        DatabaseManager main2 = org.daemoxcp.web.Main.dbManager;
        org.daemoxcp.web.Main.dbManager = work2;
        Path panelBefore = WorkPart.panelDir;
        Path runBefore = WorkPart.runDir;
        try {
            root2.ensureMysqlUsersTable();
            check("root never creates mysql_users", !WorkTables.here(root2.get_connection(), "mysql_users") && !root2.mysqlUsersLocal()
                    && root2.mysqlUserRows().isEmpty() && root2.getMysqlUsers() == null);
            try (Statement st = root2.get_connection().createStatement()) {
                st.executeUpdate("CREATE TABLE mysql_users (id INTEGER PRIMARY KEY AUTOINCREMENT, username TEXT NOT NULL, password TEXT NOT NULL,"
                        + " database_name TEXT NOT NULL, description TEXT DEFAULT '', created_at DATETIME DEFAULT CURRENT_TIMESTAMP)");
                st.executeUpdate("INSERT INTO mysql_users (id, username, password, database_name, description, created_at) VALUES"
                        + " (4, 'u_shop', 'Shop-Pw-9', 'db_shop', 'The shop', '2026-11-28 10:00:00'),"
                        + " (9, 'u_blog', 'Blog-Pw-3', 'db_blog', '', '2026-11-29 09:00:00')");
            }
            String unprepared = WorkTables.moveIfHere(root2, WorkTables.MYSQL_USERS, null, a -> {
                try { return WorkTables.importRows(a); } catch (Exception e) { return null; }
            });
            check("a table of before (no site column) not given its column first: not moved, kept (" + unprepared + ")",
                    unprepared != null && unprepared.startsWith("NOT moved") && WorkTables.here(root2.get_connection(), "mysql_users"));
            check("before the move root reads its own table, the column site added to it", root2.mysqlUsersLocal() && root2.mysqlUserRows().size() == 2
                    && "Shop-Pw-9".equals(root2.mysqlUserPassword("u_shop", "db_shop"))
                    && root2.mysqlUserRows().stream().allMatch(r -> r.getString("site").isEmpty()));
            // As WorkPart.moveTables does: the column site added to root's own table first (MYSQL-ACCOUNT-CERTS.md stage 2).
            String m = WorkTables.moveIfHere(root2, WorkTables.MYSQL_USERS, DatabaseManager::addMysqlUsersSite, a -> {
                try { return WorkTables.importRows(a); } catch (Exception e) { return null; }
            });
            check("moved (" + m + ")", m != null && m.startsWith("DONE: mysql_users moved") && m.contains("(2 rows)")
                    && !WorkTables.here(root2.get_connection(), "mysql_users"));
            check("  the work part has them, ids and dates kept, no site", work2.mysqlUserRows().size() == 2 && work2.mysqlUserRows().get(0).getInt("id") == 9
                    && "2026-11-28 10:00:00".equals(work2.mysqlUserRows().get(1).getString("created_at"))
                    && work2.mysqlUserRows().stream().allMatch(r -> r.getString("site").isEmpty()));
            check("  a site given and taken back (setMysqlUserSite, clearMysqlUsersSite)", work2.setMysqlUserSite("u_shop", "shop.example.com")
                    && work2.mysqlUserRows().get(1).getString("site").equals("shop.example.com") && work2.clearMysqlUsersSite("shop.example.com") == 1
                    && work2.mysqlUserRows().get(1).getString("site").isEmpty() && !work2.setMysqlUserSite("u_none", "shop.example.com"));
            DatabaseManager.mysqlUsersFromWorkPart = () -> {
                try { return WorkTables.validRows(WorkTables.MYSQL_USERS, WorkTables.rows(new JSONObject().put("table", "mysql_users")).getJSONArray("rows")); }
                catch (Exception e) { return null; }
            };
            org.json.JSONArray mixed = new org.json.JSONArray().put(new JSONObject().put("id", 1).put("username", "u_ok").put("password", "Pw-1")
                    .put("database_name", "db_ok")).put(new JSONObject().put("id", 2).put("username", "u'; DROP").put("password", "Pw-1")
                    .put("database_name", "db_x"));
            check("rows from the work part checked one by one: the one of another shape left out",
                    WorkTables.validRows(WorkTables.MYSQL_USERS, mixed).length() == 1);
            check("once moved, root reads the work part's: newest first, password, description, counts, exists",
                    root2.mysqlUserRows().size() == 2 && "u_blog".equals(root2.mysqlUserRows().get(0).getString("username"))
                    && "Blog-Pw-3".equals(root2.mysqlUserPassword("u_blog", "db_blog")) && "The shop".equals(root2.getMysqlDescriptionByDatabase("db_shop"))
                    && root2.countMysqlUsers() == 2 && root2.countMysqlDatabases() == 2 && root2.mysqlUserExists("u_shop", "db_shop")
                    && !root2.mysqlUserExists("u_shop", "db_blog") && "u_shop".equals(root2.mysqlUserOfDatabase("db_shop")));
            check("  and writes nothing itself", !root2.insertMysqlUser("u_x", "Pw-1", "db_x", "") && !root2.updateMysqlUserPassword("u_shop", "db_shop", "New-1")
                    && !root2.deleteMysqlUser("u_shop", "db_shop") && !root2.updateMysqlUserDescription("u_shop", "db_shop", "x")
                    && work2.mysqlUserRows().size() == 2 && "Shop-Pw-9".equals(work2.mysqlUserPassword("u_shop", "db_shop")));
            // A table here again (by hand, an older jar) while the work part has the users: still nothing written in it.
            try (Statement st = root2.get_connection().createStatement()) {
                st.executeUpdate("CREATE TABLE mysql_users (id INTEGER PRIMARY KEY AUTOINCREMENT, username TEXT NOT NULL, password TEXT NOT NULL,"
                        + " database_name TEXT NOT NULL, description TEXT DEFAULT '', created_at DATETIME DEFAULT CURRENT_TIMESTAMP)");
                st.executeUpdate("INSERT INTO mysql_users (id, username, password, database_name) VALUES (50, 'u_stale', 'Stale-1', 'db_stale')");
            }
            boolean none = !root2.insertMysqlUser("u_x", "Pw-1", "db_x", "") && !root2.updateMysqlUserPassword("u_stale", "db_stale", "New-1")
                    && !root2.deleteMysqlUser("u_stale", "db_stale") && !root2.updateMysqlUserDescription("u_stale", "db_stale", "x");
            String left;
            try (Statement st = root2.get_connection().createStatement(); java.sql.ResultSet rs = st.executeQuery(
                    "SELECT count(*) || ':' || password || ':' || description FROM mysql_users")) { rs.next(); left = rs.getString(1); }
            check("  with a table here again: still nothing written in it (" + left + "), the work part's read", none && "1:Stale-1:".equals(left)
                    && root2.mysqlUserRows().size() == 2);
            try (Statement st = root2.get_connection().createStatement()) { st.executeUpdate("DROP TABLE mysql_users"); }
            Path wc = Files.createDirectories(dir.resolve("panel4c").resolve("work-config"));
            WorkPart.panelDir = dir.resolve("panel4c");
            // Never the socket of a panel installed on this server: its own list of users would be put aside.
            WorkPart.runDir = Files.createDirectories(dir.resolve("run4c"));
            String first = ".before-reinstall-20261222T031400Z", second = ".before-return-20261222T050000Z";
            Path mark = wc.resolve("clear-mysql-users");
            check("MySQL installed again from the terminal, once moved: asked with a mark in work-config/, nothing changed here or there",
                    root2.mysqlUsersFollow(first, null) && new JSONObject(Files.readString(mark)).getString("keep").equals(first) && work2.mysqlUserRows().size() == 2);
            check("  put back before the panel starts: the mark gone, nothing to do", root2.mysqlUsersFollow(second, first) && !Files.exists(mark));
            String rowsBefore = work2.mysqlUserRows().toString();
            org.daemoxcp.web.Main.dbManager = work2;
            JSONObject done = WorkTables.swapMysqlUsers(new JSONObject().put("keep", first));
            check("the work part: the list kept under the name (" + done + "), a new MySQL has no user", done.getInt("kept") == 2 && work2.mysqlUserRows().isEmpty());
            work2.insertMysqlUser("u_new", "New-Pw-1", "db_new", "");
            done = WorkTables.swapMysqlUsers(new JSONObject().put("keep", first));
            check("  asked twice: done once, the user made since is there (" + done + ")", done.getInt("kept") == 0 && work2.mysqlUserRows().size() == 1);
            done = WorkTables.swapMysqlUsers(new JSONObject().put("keep", second).put("back", first));
            check("  the MySQL of before put back: its users as they were, ids, passwords and dates (" + done + ")", done.getInt("back") == 2
                    && work2.mysqlUserRows().toString().equals(rowsBefore) && "Shop-Pw-9".equals(work2.mysqlUserPassword("u_shop", "db_shop")));
            String third = ".before-return-20261222T060000Z";
            WorkTables.swapMysqlUsers(new JSONObject().put("keep", third).put("back", second));
            check("  and the one of the meantime", work2.mysqlUserRows().size() == 1 && "New-Pw-1".equals(work2.mysqlUserPassword("u_new", "db_new")));
            WorkTables.swapMysqlUsers(new JSONObject().put("keep", ".before-return-20261222T070000Z").put("back", third));
            boolean refusedName = false;
            try {
                WorkTables.swapMysqlUsers(new JSONObject().put("keep", "x'; DROP TABLE mysql_users"));
            } catch (IllegalArgumentException e) {
                refusedName = true;
            }
            check("  a name of another shape refused; the first list there again", refusedName && work2.mysqlUserRows().toString().equals(rowsBefore));
            org.daemoxcp.web.Main.dbManager = root2;
            check("a row of another shape is refused: a quote in the user, a line break in the description, a site that is no site's name",
                    !WorkTables.validMysqlUser(new JSONObject().put("id", 1).put("username", "u'x").put("password", "p").put("database_name", "d"))
                    && !WorkTables.validMysqlUser(new JSONObject().put("id", 1).put("username", "u").put("password", "p").put("database_name", "d")
                            .put("description", "a\nb"))
                    && !WorkTables.validMysqlUser(new JSONObject().put("id", 1).put("username", "u").put("password", "p").put("database_name", "d")
                            .put("site", "../etc"))
                    && WorkTables.validMysqlUser(new JSONObject().put("id", 1).put("username", "u").put("password", "p").put("database_name", "d")
                            .put("site", "shop.example.com")));
            DatabaseManager.mysqlUsersFromWorkPart = () -> null;
            check("the work part not answering: no user, nothing falls back", root2.mysqlUserRows().isEmpty() && "".equals(root2.mysqlUserPassword("u_shop", "db_shop")));
        } finally {
            DatabaseManager.mysqlUsersFromWorkPart = null;
            org.daemoxcp.web.Main.dbManager = main2;
            WorkPart.panelDir = panelBefore;
            WorkPart.runDir = runBefore;
        }

        System.out.println("\n== 4e. Root's configuration once mysql_users is the work part's (stage 4b) ==");
        DatabaseManager rootCfg = new DatabaseManager("jdbc:sqlite:" + dir.resolve("rootCfg.db"));
        check("a new database: the configuration is missing", rootCfg.configMissing());
        rootCfg.create_tables();
        rootCfg.insert_data_default();
        try (Statement st = rootCfg.get_connection().createStatement()) { st.executeUpdate("DROP TABLE mysql_users"); }
        check("  made, then mysql_users moved away: no longer missing, though only one of check_tables' two is here",
                !rootCfg.configMissing() && rootCfg.check_tables() == 1);
        check("  the default row is added only to an empty table", !rootCfg.insert_data_default() && configRows(rootCfg) == 1);
        try (Statement st = rootCfg.get_connection().createStatement()) {
            st.executeUpdate("UPDATE config SET panel_ip = '203.0.113.10'");
            for (int i = 0; i < 3; i++) st.executeUpdate("INSERT INTO config (panel_port, panel_ip) VALUES ('2096', '127.0.0.1')");
        }
        int removed = rootCfg.removeExtraConfigRows();
        String kept;
        try (Statement st = rootCfg.get_connection().createStatement(); java.sql.ResultSet rs = st.executeQuery("SELECT id || ':' || panel_ip FROM config")) {
            rs.next();
            kept = rs.getString(1);
        }
        check("the rows every start added: removed (" + removed + "), the panel's own first row kept (" + kept + ")",
                removed == 3 && configRows(rootCfg) == 1 && "1:203.0.113.10".equals(kept));
        check("  the second start removes nothing", rootCfg.removeExtraConfigRows() == 0);
        if (Files.isRegularFile(Path.of("src/main/java/org/daemoxcp/web/Main.java"))) {
            // The start and the terminal's commands are in classes of their own since CLASS-SPLIT.md stage 4.
            boolean none = true;
            for (String f : List.of("Main", "RootPartStart", "ConsoleCommands", "ServerSetup"))
                none &= !Files.readString(Path.of("src/main/java/org/daemoxcp/web/" + f + ".java")).contains("check_tables()");
            check("the start decides a new installation on the configuration table, never on check_tables' count", none);
        }

        System.out.println("\n== 4d. Kafka's tables, as stage 4 moves them ==");
        DatabaseManager root3 = new DatabaseManager("jdbc:sqlite:" + dir.resolve("root3.db"));
        root3.ownsCloudflare = false; root3.ownsMysqlUsers = false; root3.ownsKafka = false;
        DatabaseManager work3 = new DatabaseManager("jdbc:sqlite:" + dir.resolve("work3.db"));
        DatabaseManager main3 = org.daemoxcp.web.Main.dbManager;
        org.daemoxcp.web.Main.dbManager = work3;
        try {
            root3.ensureKafkaTables();
            check("root never creates Kafka's tables", !WorkTables.here(root3.get_connection(), "kafka_presets")
                    && !WorkTables.here(root3.get_connection(), "kafka_connectors") && !root3.kafkaLocal());
            work3.ensureKafkaTables();
            try (Statement st = root3.get_connection().createStatement()) {
                // An older panel's tables, with their columns, made the same way as the work part's.
                st.executeUpdate("ATTACH DATABASE '" + dir.resolve("work3.db") + "' AS w");
                st.executeUpdate("CREATE TABLE kafka_connectors AS SELECT * FROM w.kafka_connectors WHERE 0");
                st.executeUpdate("CREATE TABLE kafka_presets AS SELECT * FROM w.kafka_presets WHERE 0");
                st.executeUpdate("DETACH DATABASE w");
                st.executeUpdate("INSERT INTO kafka_connectors (id, connector_name, description, topic_prefix, database_name, created_at)"
                        + " VALUES (2, 'shop-cdc', 'The shop', 'shop', 'db_shop', '2026-11-28 10:00:00')");
                st.executeUpdate("INSERT INTO kafka_presets (id, preset_name, description, conn_type, base_name, db_host, db_port, db_user,"
                        + " db_password, db_name, topic_prefix, ssl_mode, snapshot_mode, max_request_size, buffer_memory, batch_size,"
                        + " table_include_list, table_exclude_list, heartbeat_interval, poll_interval, include_schema_changes, created_at, updated_at)"
                        + " VALUES (5, 'shop preset è', '', 'remote', 'shop', 'db.example.net', '3306', 'cdc', 'Preset-Pw-3', 'db_shop', 'shop', 'required',"
                        + " 'initial', 20971520, 41943040, 32768, 'db_shop.orders', '', 5000, 100, 1, '2026-11-28 10:00:00', '2026-11-28 11:00:00')");
            }
            check("before the move root reads its own", root3.kafkaLocal() && root3.kafkaRows("kafka_connectors").size() == 1
                    && root3.getKafkaPreset("shop preset è") != null);
            for (WorkTables.Table t : java.util.List.of(WorkTables.KAFKA_CONNECTORS, WorkTables.KAFKA_PRESETS)) {
                String m = WorkTables.moveIfHere(root3, t, null, a -> {
                    try { return WorkTables.importRows(a); } catch (Exception e) { return null; }
                });
                check("moved (" + m + ")", m != null && m.startsWith("DONE: " + t.name() + " moved") && m.contains("(1 row)"));
            }
            DatabaseManager.kafkaFromWorkPart = name -> {
                try {
                    WorkTables.Table t = name.equals("kafka_connectors") ? WorkTables.KAFKA_CONNECTORS : WorkTables.KAFKA_PRESETS;
                    return WorkTables.validRows(t, WorkTables.rows(new JSONObject().put("table", name)).getJSONArray("rows"));
                } catch (Exception e) { return null; }
            };
            JSONObject preset = root3.getKafkaPreset("shop preset è");
            check("once moved, root's connector creation reads the preset (a name with spaces and an accent, as the page allows) from the"
                    + " work part, its password revealed, its fields as stored",
                    preset != null && "Preset-Pw-3".equals(preset.optString("dbPassword")) && "db_shop.orders".equals(preset.optString("tableIncludeList"))
                    && "3306".equals(preset.optString("dbPort")) && "db.example.net".equals(preset.optString("dbHost")));
            check("  and the connectors' rows", root3.kafkaRows("kafka_connectors").size() == 1
                    && "The shop".equals(root3.kafkaRows("kafka_connectors").get(0).optString("description")));
            check("  root writes no preset nor description", !root3.saveKafkaPreset(new JSONObject().put("presetName", "x"))
                    && !root3.updateKafkaConnectorDescription("shop-cdc", "x") && root3.deleteKafkaPreset("shop preset è") < 0
                    && root3.listKafkaPresets() == null && root3.getKafkaConnectors() == null);
            JSONObject bad = new JSONObject(work3.kafkaRows("kafka_presets").get(0).toString()).put("db_password", "pw\nextra.line=1");
            check("a preset whose password has a line break: refused (it would add a line to a connector's secrets file)",
                    !WorkTables.validKafkaPreset(bad) && WorkTables.validKafkaPreset(work3.kafkaRows("kafka_presets").get(0)));
            // FreeBSD Web Panel kept a preset naming 101 tables in 1621 characters on a real server; the move refused
            // it at 1000 and the update went back (20/12/2026).
            StringBuilder tables = new StringBuilder();
            for (int i = 1; tables.length() < 1600; i++) {
                tables.append(i == 1 ? "" : ",").append("db_shop.orders_").append(i);
            }
            JSONObject longList = new JSONObject(work3.kafkaRows("kafka_presets").get(0).toString()).put("id", 6)
                    .put("preset_name", "many tables").put("table_include_list", tables.toString());
            JSONObject imported;
            try {
                imported = WorkTables.importRows(new JSONObject().put("table", "kafka_presets")
                        .put("rows", new JSONArray().put(longList)));
            } catch (java.sql.SQLException e) {
                System.out.println("  (the import: " + e.getMessage() + ")");
                imported = new JSONObject();
            }
            JSONObject stored = null;
            for (JSONObject r : work3.kafkaRows("kafka_presets")) if (r.optInt("id") == 6) stored = r;
            check("a preset naming " + tables.toString().split(",").length + " tables in " + tables.length()
                    + " characters, as FreeBSD Web Panel kept one: moved as it is",
                    imported.optInt("written") == 1 && stored != null
                    && tables.toString().equals(stored.optString("table_include_list")));
            String max = "a".repeat(WorkTables.MAX_TABLE_LIST);
            check("  as long as the page keeps one (" + max.length() + " characters), not longer; never a line break",
                    WorkTables.validKafkaPreset(new JSONObject(longList.toString()).put("table_exclude_list", max))
                    && !WorkTables.validKafkaPreset(new JSONObject(longList.toString())
                            .put("table_exclude_list", max + "a"))
                    && !WorkTables.validKafkaPreset(new JSONObject(longList.toString())
                            .put("table_include_list", "db_shop.orders\ndb_shop.users")));
            check("a connector's name that is an option or has a slash: refused",
                    !WorkTables.validKafkaConnector(new JSONObject().put("id", 1).put("connector_name", "../x"))
                    && !WorkTables.validKafkaConnector(new JSONObject().put("id", 1).put("connector_name", "a b")));
        } finally {
            DatabaseManager.kafkaFromWorkPart = null;
            org.daemoxcp.web.Main.dbManager = main3;
        }

        System.out.println("\n== 4b. The work folder's owners ==");
        Path wf = Files.createDirectories(dir.resolve("wf"));
        Path wtmp = Files.createDirectories(wf.resolve("tmp"));
        Path db = Files.writeString(wf.resolve("work.db"), "x");
        Path inner = Files.writeString(wtmp.resolve("lib.so"), "x");
        String me = System.getProperty("user.name");
        check("all the owner's: none foreign", WorkPart.foreignOwned(wf, me) == 0);
        if ("root".equals(me)) {
            var lookup = wf.getFileSystem().getUserPrincipalLookupService();
            Files.setOwner(db, lookup.lookupPrincipalByName("nobody"));
            Files.setOwner(inner, lookup.lookupPrincipalByName("nobody"));
            Path link = Files.createSymbolicLink(wf.resolve("link"), Path.of("/etc/master.passwd"));
            Files.getFileAttributeView(link, java.nio.file.attribute.PosixFileAttributeView.class, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                    .setOwner(lookup.lookupPrincipalByName("nobody"));
            check("as root: the database, a file in tmp/ and a link of nobody's are 3 of another owner (" + WorkPart.foreignOwned(wf, me) + ")",
                    WorkPart.foreignOwned(wf, me) == 3);
            check("  as nobody: only tmp/ (root's); the link is nobody's itself, its target root's not looked at ("
                    + WorkPart.foreignOwned(wf, "nobody") + ")", WorkPart.foreignOwned(wf, "nobody") == 1);
            foreignOwnedRace(dir);
        }

        System.out.println("\n== 5. No system command in the work part ==");
        org.daemoxcp.web.util.Shell.workPartOnly();
        boolean refused;
        try {
            refused = !org.daemoxcp.web.util.Shell.run(java.time.Duration.ofSeconds(5), "/usr/bin/true").success();
        } catch (SecurityException e) {
            refused = true;
        }
        check("/usr/bin/true refused", refused && org.daemoxcp.web.util.Shell.inWorkPart());
        boolean shell;
        try {
            shell = !org.daemoxcp.web.util.Shell.run(java.time.Duration.ofSeconds(5), "/bin/sh", "-c", "id").success();
        } catch (SecurityException e) {
            shell = true;
        }
        boolean relative;
        try {
            relative = !org.daemoxcp.web.util.Shell.run(java.time.Duration.ofSeconds(5), "sh", "-c", "id").success();
        } catch (SecurityException e) {
            relative = true;
        }
        check("a shell refused, by its path and by its name (Shell resolves a name with its fixed PATH first)", shell && relative);
        Path consumer = Path.of("/usr/local/share/java/kafka/bin/kafka-console-consumer.sh");
        check("Kafka's console consumer is one of the work part's programs (stage 4b), nothing else of Kafka's but the topics tool",
                org.daemoxcp.web.util.Shell.WORK_PART_PROGRAMS.contains(consumer.toString())
                && org.daemoxcp.web.util.Shell.WORK_PART_PROGRAMS.stream().filter(p -> p.contains("/kafka/")).count() == 2);
        if (Files.isExecutable(Path.of(MysqlClient.MYSQL)))
            check("/usr/local/bin/mysql --version: allowed", org.daemoxcp.web.util.Shell.run(java.time.Duration.ofSeconds(10), MysqlClient.MYSQL, "--version").success());

        try (var s = Files.walk(dir)) { s.sorted(java.util.Comparator.reverseOrder()).forEach(f -> f.toFile().delete()); }
        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static int configRows(DatabaseManager db) throws java.sql.SQLException {
        try (Statement st = db.get_connection().createStatement(); java.sql.ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM config")) {
            rs.next();
            return rs.getInt(1);
        }
    }

    static JSONObject row(int id, String label, String email, String token, String verified, String created) {
        return new JSONObject().put("id", id).put("label", label).put("email", email).put("api_token", token)
                .put("verified_at", verified).put("created_at", created);
    }

    /**
     * WorkPart.useWorkPartTables on a database, as at the panel's start: whether it took the Cloudflare accounts for
     * moved. The readers it sets, and the switch, put back as they were.
     */
    static boolean movedAtStart(DatabaseManager db) {
        var keepUsers = DatabaseManager.mysqlUsersFromWorkPart;
        var keepKafka = DatabaseManager.kafkaFromWorkPart;
        boolean keepMoved = DatabaseManager.cloudflareMoved;
        DatabaseManager.cloudflareMoved = false;
        try {
            WorkPart.useWorkPartTables(db);
            return DatabaseManager.cloudflareMoved;
        } finally {
            DatabaseManager.mysqlUsersFromWorkPart = keepUsers;
            DatabaseManager.kafkaFromWorkPart = keepKafka;
            DatabaseManager.cloudflareMoved = keepMoved;
        }
    }
}
