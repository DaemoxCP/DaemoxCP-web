package org.daemoxcp.web.system;

import org.json.JSONObject;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;

/**
 * The protected packages the others' new versions depend on (PackageOrder): which go before in "Update everything", which
 * are only unlocked meanwhile. The case is a real server's, 22/12/2026: sqlite3 protected, PHP's new version depends on
 * it, and pkg planned a second SQLite in its place, with sqlite3 older than the catalogue and up to date alike.
 *
 * <ol>
 *   <li>The packages sorted from pkg's answers: protected with an update, protected and up to date, held back,
 *   unprotected.</li>
 *   <li>The dependencies read, and what is needed: directly, through a package that changes, through one not installed;
 *   never through one that does not change, never a package held back, never one of those asked.</li>
 *   <li>The order of the steps: as they came when nothing is needed, a needed one before, the unprotected packages
 *   included, and two that need each other without an endless round.</li>
 * </ol>
 *
 * Usage: java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.PackageOrderTest
 */
public class PackageOrderTest {

    private static int failed = 0;

    private static void check(String what, boolean ok) {
        System.out.println((ok ? "  ok   " : "  NO   ") + what);
        if (!ok) failed++;
    }

    /** A catalogue that answers from a table, and remembers what it was asked. */
    private static final List<String> asked = new ArrayList<>();
    private static Function<Collection<String>, Map<String, Set<String>>> catalogue(Map<String, Set<String>> table) {
        return names -> {
            asked.addAll(names);
            Map<String, Set<String>> r = new HashMap<>();
            for (String n : names) if (table.containsKey(n)) r.put(n, table.get(n));
            return r;
        };
    }

    private static String need(PackageOrder.Installed here, Map<String, Set<String>> table, String... packages) {
        PackageOrder.Need n = PackageOrder.need(List.of(packages), here, catalogue(table));
        return "first " + n.first() + " unlock " + n.unlock();
    }

    /** An installation from the panel, on a fake pkg: sqlite3 protected, and fail2ban's Python uses it. */
    private static void installing() throws Exception {
        System.out.println("\n== 4. An installation from the panel ==");
        Path dir = Files.createTempDirectory("package-order"), keepList = PackageQueue.list, keepTurn = PackageQueue.turnLock;
        var keepShell = PackagePlan.answers;
        var keepSnapshot = PackageQueue.snapshot;
        Runnable keepRule = PackageOrder.lockRule;
        Set<String> locked = new TreeSet<>(Set.of("sqlite3"));
        List<String> did = new ArrayList<>();
        boolean[] older = {false}, unlockFails = {false};
        try {
            PackageQueue.list = dir.resolve("locks-list");
            PackageQueue.turnLock = dir.resolve("package-turn.lock");
            PackageQueue.snapshot = () -> new JSONObject();
            PackageOrder.lockRule = () -> did.add("rule, turn held by " + (PackageQueue.holderId() != null) + ", sqlite3 locked " + locked.contains("sqlite3"));
            PackagePlan.answers = (limit, script, values) -> {
                int code = 0;
                String out = "";
                if (script.startsWith("pkg query '%n\t%v\t%k'")) out = "sqlite3\t3.55.0,1\t" + (locked.contains("sqlite3") ? 1 : 0) + "\ncurl\t8.1\t0\n";
                else if (script.startsWith("pkg version -U")) out = older[0] ? "sqlite3-3.55.0,1   <   needs updating (remote has 3.56.0,1)\n" : "";
                else if (script.startsWith("pkg rquery")) {
                    if (List.of(values).contains("security/py-fail2ban")) out = "py312-fail2ban py312-sqlite3\n";
                    if (List.of(values).contains("py312-sqlite3")) out += "py312-sqlite3 sqlite3\n";
                } else if (script.startsWith("pkg unlock")) {
                    did.add("unlock " + values[0] + ", list " + PackageQueue.statePresent());
                    if (unlockFails[0]) code = 1; else locked.remove(values[0]);
                } else if (script.startsWith("pkg lock")) { did.add("lock " + values[0]); locked.add(values[0]); }
                else if (!script.startsWith("pkg info -e")) { did.add("?? " + script); code = 1; }
                return new org.daemoxcp.web.util.Shell.Result(code, out, false, List.of());
            };
            List<String> fail2ban = List.of("security/py-fail2ban"), log = new ArrayList<>();
            Runnable work = () -> did.add("work, sqlite3 locked " + locked.contains("sqlite3"));

            String why = PackageOrder.installing(fail2ban, n -> false, "fail2ban", log::add, work);
            check("sqlite3 unlocked with the list on disk, the work, locked again, then the panel's rule with the turn held: " + did, why == null
                    && did.equals(List.of("unlock sqlite3, list true", "work, sqlite3 locked false", "lock sqlite3", "rule, turn held by true, sqlite3 locked true")));
            check("  no list left, the turn released", !PackageQueue.statePresent() && PackageQueue.holderId() == null);

            did.clear();
            try {
                PackageOrder.installing(fail2ban, n -> false, "fail2ban", log::add, () -> { throw new IllegalStateException("on purpose"); });
                check("the work's error reaches who asked", false);
            } catch (IllegalStateException e) {
                check("the work failing: locked again all the same, no list left, the turn released: " + did, locked.contains("sqlite3")
                        && !PackageQueue.statePresent() && PackageQueue.holderId() == null);
            }

            did.clear();
            unlockFails[0] = true;
            why = PackageOrder.installing(fail2ban, n -> false, "fail2ban", log::add, work);
            unlockFails[0] = false;
            check("not unlocked: said (" + why + "), the work not started: " + did, why != null && did.stream().noneMatch(d -> d.startsWith("work"))
                    && locked.contains("sqlite3") && !PackageQueue.statePresent());

            did.clear();
            older[0] = true;
            why = PackageOrder.installing(fail2ban, n -> false, "fail2ban", log::add, work);
            check("sqlite3 older than the catalogue: refused, nothing done: " + why, why != null && why.contains("sqlite3") && did.isEmpty());
            check("  said before too, for the page", why != null && why.equals(PackageOrder.notInstallable(fail2ban)));
            older[0] = false;
            check("  and nothing to say once it is updated", PackageOrder.notInstallable(fail2ban) == null);

            Files.writeString(PackageQueue.list, "nginx\n");
            why = PackageOrder.installing(fail2ban, n -> false, null, log::add, work);
            check("a list of an interrupted job on disk: nothing unlocked, the list left as it is: " + why, why != null && did.isEmpty()
                    && Files.readString(PackageQueue.list).equals("nginx\n"));
        } finally {
            PackageQueue.list = keepList;
            PackageQueue.turnLock = keepTurn;
            PackageQueue.snapshot = keepSnapshot;
            PackagePlan.answers = keepShell;
            PackageOrder.lockRule = keepRule;
            try (var s = Files.walk(dir)) { for (Path q : s.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(q); }
        }
    }

    public static void main(String[] args) throws Exception {
        System.out.println("== 1. The packages, sorted ==");
        Map<String, String[]> inst = new LinkedHashMap<>();
        inst.put("sqlite3", new String[]{"3.53.4,1", "1"});
        inst.put("php84", new String[]{"8.4.26", "1"});
        inst.put("openjdk25", new String[]{"25.0.4", "1"});
        inst.put("libedit", new String[]{"3.1", "0"});
        inst.put("nginx", new String[]{"1.30.9", "1"});
        inst.put("openjdk21", new String[]{"21.0.13", "1"});
        inst.put("curl", new String[]{"8.20.0", "0"});
        Map<String, String> newer = Map.of("sqlite3", "3.55.0,1", "php84", "8.4.28", "openjdk25", "25.0.5", "curl", "8.24.0");
        List<String> questions = new ArrayList<>();
        Function<JSONObject, String> held = x -> {
            questions.add(x.getString("name") + " " + x.getString("version") + " " + x.getString("to"));
            return x.getString("name").startsWith("openjdk") ? "the panel runs on it" : null;
        };
        PackageOrder.Installed here = PackageOrder.sort(inst, newer, held);
        check("protected with an update: sqlite3 and php84, not the one held back", here.older().equals(Set.of("sqlite3", "php84")));
        check("protected and up to date: nginx, not the held one", here.current().equals(Set.of("nginx")));
        check("what no plan changes: libedit, and the held ones", here.same().equals(Set.of("libedit", "openjdk25", "openjdk21")));
        check("unprotected with an update: curl", here.plain().equals(Set.of("curl")));
        check("the rule was asked with the two versions, the same one twice when nothing is newer, and only of the protected ones",
                questions.contains("openjdk25 25.0.4 25.0.5") && questions.contains("nginx 1.30.9 1.30.9")
                        && questions.stream().noneMatch(q -> q.startsWith("curl") || q.startsWith("libedit")));

        System.out.println("\n== 2. What is needed ==");
        Map<String, Set<String>> read = PackageOrder.readDependencies("php84-sqlite3 php84\nphp84-sqlite3 sqlite3\n\npkg: something went wrong\nphp84 libxml2\nbad;name x\n");
        check("pkg rquery's lines read, the others skipped", read.equals(Map.of("php84-sqlite3", Set.of("php84", "sqlite3"), "php84", Set.of("libxml2"))));
        check("nothing read: nothing", PackageOrder.readDependencies(null).isEmpty() && PackageOrder.readDependencies("").isEmpty());

        Map<String, Set<String>> table = new HashMap<>();
        table.put("php84-sqlite3", Set.of("php84", "sqlite3"));
        table.put("sqlite3", Set.of("libedit"));
        table.put("libedit", Set.of("php84"));                      // up to date: what it needs does not count
        table.put("fail2ban", Set.of("py312-sqlite3", "python312"));
        table.put("py312-sqlite3", Set.of("sqlite3", "python312"));  // not installed: it would come with fail2ban
        table.put("curl", Set.of("libnghttp2"));
        table.put("kafka", Set.of("openjdk25"));
        check("PHP's SQLite extension needs sqlite3, older: first", need(here, table, "php84", "php84-sqlite3").equals("first [sqlite3] unlock []"));
        asked.clear();
        check("fail2ban too, through a package not installed yet", need(here, table, "fail2ban").equals("first [sqlite3] unlock []"));
        check("  a package that does not change was not asked", !asked.contains("libedit"));
        check("curl needs none", need(here, table, "curl").equals("first [] unlock []"));
        check("the one held back is never needed (it cannot be touched now)", need(here, table, "kafka").equals("first [] unlock []"));
        check("sqlite3 does not need itself", need(here, table, "sqlite3").equals("first [] unlock []"));
        inst.put("sqlite3", new String[]{"3.55.0,1", "1"});
        PackageOrder.Installed after = PackageOrder.sort(inst, Map.of("php84", "8.4.28"), held);
        asked.clear();
        check("once sqlite3 is up to date: not first, only unlocked meanwhile", need(after, table, "php84", "php84-sqlite3").equals("first [] unlock [sqlite3]"));
        check("  what it depends on was not asked: it does not change", !asked.contains("sqlite3"));
        inst.put("sqlite3", new String[]{"3.55.0,1", "0"});
        check("not protected: nothing to do", need(PackageOrder.sort(inst, Map.of("php84", "8.4.28"), held), table, "php84", "php84-sqlite3")
                .equals("first [] unlock []"));
        table.put("a", Set.of("b"));
        table.put("b", Set.of("a"));
        check("a circle ends", need(here, table, "a").equals("first [] unlock []"));

        System.out.println("\n== 3. The order of the steps ==");
        String plain = PackageOrder.PLAIN;
        List<String> came = List.of(plain, "nginx", "php84", "kafka", "librdkafka", "sqlite3", "mysql84");
        check("nothing needed: as they came", PackageOrder.order(came, Map.of()).equals(came));
        check("PHP needs sqlite3 and librdkafka: right before it, the others where they were",
                PackageOrder.order(came, Map.of("php84", new java.util.LinkedHashSet<>(List.of("sqlite3", "librdkafka"))))
                        .equals(List.of(plain, "nginx", "sqlite3", "librdkafka", "php84", "kafka", "mysql84")));
        check("the unprotected packages need sqlite3 (py312-sqlite3): it goes before them", PackageOrder.order(came, Map.of(plain, Set.of("sqlite3")))
                .equals(List.of("sqlite3", plain, "nginx", "php84", "kafka", "librdkafka", "mysql84")));
        check("a chain: each before the one that needs it", PackageOrder.order(List.of("x", "y", "z"), Map.of("x", Set.of("y"), "y", Set.of("z")))
                .equals(List.of("z", "y", "x")));
        check("one that is not among the steps is not added", PackageOrder.order(List.of("php84"), Map.of("php84", Set.of("sqlite3"))).equals(List.of("php84")));
        List<String> circle = PackageOrder.order(List.of("x", "y"), Map.of("x", Set.of("y"), "y", Set.of("x")));
        check("two that need each other: both there, once", circle.size() == 2 && Set.copyOf(circle).equals(Set.of("x", "y")));

        installing();

        System.out.println(failed == 0 ? "\nALL OK" : "\nFAILED: " + failed);
        System.exit(failed == 0 ? 0 : 1);
    }
}
