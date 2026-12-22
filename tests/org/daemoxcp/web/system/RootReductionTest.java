package org.daemoxcp.web.system;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The closing check of ROOT-REDUCTION.md (stage 8, 30/11/2026): the lists that say what the work part does stay true to
 * the code, so a change that breaks them fails here, not on a server.
 *
 * <ol>
 *   <li>The work part's routes, split routes and stream routes are routes of the panel, none in two lists, none the web
 *       part's own: every other route is root's.</li>
 *   <li>Every action a split route sends to the work part is an action of that route's handler; the stream's creations
 *       are operations the stream starts.</li>
 *   <li>The programs the work part may start are exactly the five reviewed ones.</li>
 *   <li>Every root operation is used only by routes of the work part, and every one is checked in WorkOpsTest.</li>
 * </ol>
 *
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.RootReductionTest   # from the project's folder
 */
public class RootReductionTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    public static void main(String[] args) throws Exception {
        Set<String> paths = new HashSet<>();
        for (org.daemoxcp.web.webserver.Routes.Route r : org.daemoxcp.web.webserver.Routes.all()) paths.add(r.path());

        System.out.println("== 1. The routes ==");
        Set<String> work = new TreeSet<>(WorkPart.ROUTES), split = new TreeSet<>(WorkPart.SPLIT_ROUTES.keySet()),
                stream = new TreeSet<>(WorkPart.STREAM_ROUTES);
        Set<String> unknown = new TreeSet<>();
        for (Set<String> s : java.util.List.of(work, split, stream)) for (String p : s) if (!paths.contains(p)) unknown.add(p);
        check("every route the work part serves is a route of the panel (" + (work.size() + split.size() + stream.size()) + ")"
                + (unknown.isEmpty() ? "" : ": not one: " + unknown), unknown.isEmpty());
        Set<String> twice = new TreeSet<>();
        for (String p : work) if (split.contains(p) || stream.contains(p)) twice.add(p);
        for (String p : split) if (stream.contains(p)) twice.add(p);
        check("none in two lists" + (twice.isEmpty() ? "" : ": " + twice), twice.isEmpty());
        Set<String> web = new TreeSet<>();
        for (Set<String> s : java.util.List.of(work, split, stream))
            for (String p : s) if (org.daemoxcp.web.webserver.SSLWebServer.WEB_PART_ROUTES.contains(p)) web.add(p);
        check("none the web part's own" + (web.isEmpty() ? "" : ": " + web), web.isEmpty());
        int rootOnly = 0;
        for (String p : paths) if (!work.contains(p) && !split.contains(p) && !stream.contains(p)
                && !org.daemoxcp.web.webserver.SSLWebServer.WEB_PART_ROUTES.contains(p)) rootOnly++;
        System.out.println("    the panel's routes: " + paths.size() + "; the work part's " + work.size() + ", split " + split.size()
                + ", streams " + stream.size() + "; root's alone " + rootOnly);

        System.out.println("\n== 2. The split actions ==");
        java.lang.reflect.Field f = Class.forName("org.daemoxcp.web.handlers.kafka.KafkaApi").getDeclaredField("ACTIONS");
        f.setAccessible(true);
        Set<String> kafka = ((java.util.Map<?, ?>) f.get(null)).keySet().stream().map(String::valueOf).collect(java.util.stream.Collectors.toSet());
        Set<String> notKafka = new TreeSet<>(WorkPart.KAFKA_ACTIONS);
        notKafka.removeAll(kafka);
        Set<String> notJobs = new TreeSet<>(WorkPart.JOB_ACTIONS);
        notJobs.removeAll(kafka);
        check("the Kafka page's actions sent to the work part are actions of KafkaApi (" + WorkPart.KAFKA_ACTIONS.size() + ")"
                + (notKafka.isEmpty() && notJobs.isEmpty() ? "" : ": not ones: " + notKafka + notJobs), notKafka.isEmpty() && notJobs.isEmpty());
        Path mca = Path.of("src/main/java/org/daemoxcp/web/handlers/mysql/MysqlConfigApi.java");
        Path stream0 = Path.of("src/main/java/org/daemoxcp/web/handlers/kafka/KafkaJobs.java");
        if (Files.isRegularFile(mca) && Files.isRegularFile(stream0)) {
            Set<String> cases = new HashSet<>();
            Matcher m = Pattern.compile("case \"([a-z_]+)\":").matcher(Files.readString(mca));
            while (m.find()) cases.add(m.group(1));
            Set<String> notMysql = new TreeSet<>(WorkPart.MYSQL_CONFIG_ACTIONS);
            notMysql.removeAll(cases);
            check("the MySQL page's actions sent to the work part are actions of MysqlConfigApi (" + WorkPart.MYSQL_CONFIG_ACTIONS.size() + ")"
                    + (notMysql.isEmpty() ? "" : ": not ones: " + notMysql), notMysql.isEmpty() && cases.size() > WorkPart.MYSQL_CONFIG_ACTIONS.size());
            // stream_start starts only the stream's operations (KafkaEventStream.ACTIONS): the work part's creations among
            // them, the full reset among them and never the work part's.
            String jobs = Files.readString(stream0);
            Set<String> started = org.daemoxcp.web.handlers.kafka.KafkaEventStream.ACTIONS;
            Set<String> handed = org.daemoxcp.web.handlers.kafka.KafkaEventStream.WORK_PART_ACTIONS;
            check("the stream's creations handed to the work part are operations the stream starts " + handed + " of " + new TreeSet<>(started),
                    jobs.contains("!KafkaEventStream.ACTIONS.contains(streamAction)") && started.containsAll(handed)
                            && started.contains("fullCleanup") && !handed.contains("fullCleanup"));
        } else System.out.println("    (no sources here: the two checks on them skipped)");

        System.out.println("\n== 3. The programs ==");
        Set<String> expected = Set.of("/usr/local/bin/mysql", "/usr/local/bin/mysqldump", "/usr/local/bin/pv",
                "/usr/local/share/java/kafka/bin/kafka-topics.sh", "/usr/local/share/java/kafka/bin/kafka-console-consumer.sh");
        check("the work part may start exactly the five reviewed programs " + new TreeSet<>(org.daemoxcp.web.util.Shell.WORK_PART_PROGRAMS),
                org.daemoxcp.web.util.Shell.WORK_PART_PROGRAMS.equals(expected));

        System.out.println("\n== 4. The root operations ==");
        Set<String> workRoutes = new HashSet<>(work);
        workRoutes.addAll(split);
        workRoutes.addAll(stream);
        Set<String> strayRoutes = new TreeSet<>();
        for (WorkOps.Op op : WorkOps.OPS.values()) for (String r : op.routes()) if (!workRoutes.contains(r)) strayRoutes.add(op.name() + " " + r);
        check("every operation (" + WorkOps.OPS.size() + ") is used only by routes of the work part"
                + (strayRoutes.isEmpty() ? "" : ": not: " + strayRoutes), strayRoutes.isEmpty());
        Path opsTest = Path.of("tests/org/daemoxcp/web/system/WorkOpsTest.java");
        if (Files.isRegularFile(opsTest)) {
            String t = Files.readString(opsTest);
            Set<String> unchecked = new TreeSet<>();
            for (String name : WorkOps.OPS.keySet())
                if (!name.startsWith("test_") && !t.contains("\"" + name + "\"")) unchecked.add(name);
            check("every operation is checked in WorkOpsTest" + (unchecked.isEmpty() ? "" : ": not: " + unchecked), unchecked.isEmpty());
        } else System.out.println("    (no tests' sources here: the check on WorkOpsTest skipped)");

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
