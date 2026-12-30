package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.util.Shell;

import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The way back of a package job (UPDATES-LIKE-MAIL.md, stage 1), with a pretend bectl, zfs and pkg: nothing on the
 * machine changes, and the commands it would run are recorded.
 *
 * <ul>
 *   <li>the name: its prefix, the UTC time, the job's kind made safe, and only names of that form removable;</li>
 *   <li>a system without boot environments: the job goes on and its log says so, nothing created;</li>
 *   <li>bectl create that fails, or that says 0 and the environment is not listed: refused, so no package is touched,
 *       and the job's log does not get what bectl said (r19);</li>
 *   <li>created: its name and how to go back in the log, and which data would go back with it;</li>
 *   <li>after a job that changed nothing: removed, with its origin snapshot when no other clone uses it;</li>
 *   <li>after a job that changed packages: kept, the oldest of its own pruned to three, never the one in use or the one
 *       for the next boot, never a name of another kind.</li>
 * </ul>
 *
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.PackageWayBackTest
 */
public class PackageWayBackTest {

    private static int failed = 0;

    /** The pretend machine: boot environments by name with their flags, the packages' fingerprint, the commands run. */
    static final class Pretend implements PackageWayBack.System {
        boolean hasBootEnvironments = true;
        boolean createFails;
        boolean createButNotListed;
        String inventory = "aaaa";
        final Map<String, String> environments = new java.util.LinkedHashMap<>();
        /** Where each was born: the snapshot bectl makes, or one that was there. */
        final Map<String, String> origins = new java.util.HashMap<>();
        static final String BECTL = "zroot/ROOT/default@2026-12-29-10:20:30-0";
        final Set<String> snapshots = new LinkedHashSet<>();
        final List<String> ran = new ArrayList<>();

        @Override
        public Shell.Result answer(String script, int seconds, String... values) {
            ran.add(script + (values.length == 0 ? "" : " " + String.join(" ", values)));
            if (script.startsWith("pkg query")) return ok(inventory);
            if (script.equals("bectl check")) return hasBootEnvironments ? ok("") : new Shell.Result(1, "", false, List.of());
            if (script.startsWith("bectl create")) {
                if (createFails) return new Shell.Result(1, "bectl: secret detail /zroot/ROOT", false, List.of());
                if (!createButNotListed) {
                    environments.put(values[0], "-");
                    snapshots.add(BECTL);
                    origins.put(values[0], BECTL);
                }
                return ok("");
            }
            if (script.startsWith("bectl list -H 2>/dev/null | cut -f1")) return ok(String.join("\n", environments.keySet()));
            if (script.startsWith("bectl list -H")) {
                StringBuilder b = new StringBuilder();
                for (var e : environments.entrySet()) b.append(e.getKey()).append('\t').append(e.getValue()).append("\t-\t1M\t2026-12-21 00:00\n");
                return ok(b.toString());
            }
            if (script.startsWith("zfs list -H -o name / ")) return ok("zroot/ROOT/default");
            if (script.startsWith("zfs list -H -o name \"$1\"")) return ok(values[0].equals("/var/db/mysql") ? "zroot/ROOT/default" : "zroot/other");
            if (script.startsWith("zfs get -H -o value origin")) return ok(origins.getOrDefault(values[1], "-"));
            if (script.startsWith("zfs get -H -o value clones")) return ok("");
            if (script.startsWith("bectl destroy")) {
                environments.remove(values[0]);
                return ok("");
            }
            if (script.startsWith("zfs destroy")) {
                snapshots.remove(values[0]);
                return ok("");
            }
            return new Shell.Result(127, "not pretended: " + script, false, List.of());
        }

        static Shell.Result ok(String out) {
            return new Shell.Result(0, out, false, List.of());
        }
    }

    public static void main(String[] args) {
        I18n.setProcessLanguage("en");
        PackageWayBack.System keep = PackageWayBack.system;
        try {
            names();
            noBootEnvironments();
            refused();
            createdAndRemoved();
            pruned();
        } finally {
            PackageWayBack.system = keep;
        }
        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static void names() {
        System.out.println("== The name ==");
        ZonedDateTime rome = ZonedDateTime.of(2026, 12, 21, 1, 30, 5, 0, ZoneId.of("Europe/Rome"));
        String n = PackageWayBack.nameFor("Update everything; rm -rf /", rome);
        check("the prefix, the UTC time, the kind made safe (" + n + ")", n.equals("packages-before-2026-12-21-003005-update-everything--rm--rf--"));
        check("a name of its own form is removable", PackageWayBack.OWN.matcher(n).matches());
        check("a kind of 60 letters is cut to 40", PackageWayBack.nameFor("a".repeat(60), rome).endsWith("-" + "a".repeat(40)));
        check("no kind: \"job\"", PackageWayBack.nameFor(null, rome).endsWith("-job"));
        for (String other : new String[]{"default", "before-patches-20261221", "before-jump-15-1-x", "packages-before-x", "prima-di-tutto"})
            check("not removable: " + other, PackageWayBack.destroy(other) != null);
    }

    static void noBootEnvironments() {
        System.out.println("\n== Without boot environments ==");
        Pretend m = new Pretend();
        m.hasBootEnvironments = false;
        PackageWayBack.system = m;
        List<String> log = new ArrayList<>();
        PackageWayBack.Prepared p = PackageWayBack.before(log::add, "update_everything");
        check("nothing created, the job goes on", p.name().isEmpty() && m.ran.stream().noneMatch(c -> c.startsWith("bectl create")));
        check("its log says so", log.contains(I18n.tr("server.wayBack.unsupported")));
        PackageWayBack.after(log::add, p);
        check("after: nothing to remove", m.ran.stream().noneMatch(c -> c.startsWith("bectl destroy")));
    }

    static void refused() {
        System.out.println("\n== Not created: no package touched ==");
        for (boolean notListed : new boolean[]{false, true}) {
            Pretend m = new Pretend();
            m.createFails = !notListed;
            m.createButNotListed = notListed;
            PackageWayBack.system = m;
            List<String> log = new ArrayList<>();
            String error = null;
            try {
                PackageWayBack.before(log::add, "guided");
            } catch (IllegalStateException e) {
                error = e.getMessage();
            }
            String what = notListed ? "bectl said 0 but the environment is not listed" : "bectl create failed";
            check(what + ": refused (" + error + ")", error != null && error.startsWith("I could not create the boot environment packages-before-"));
            check("  what bectl said is not in the message nor in the job's log", !error.contains("secret") && !error.contains("/zroot")
                    && log.stream().noneMatch(l -> l.contains("secret")));
        }
    }

    static void createdAndRemoved() {
        System.out.println("\n== Created, and removed when nothing changed ==");
        Pretend m = new Pretend();
        PackageWayBack.system = m;
        List<String> log = new ArrayList<>();
        PackageWayBack.Prepared p = PackageWayBack.before(log::add, "update_everything");
        check("created and listed (" + p.name() + ")", m.environments.containsKey(p.name()) && p.inventory().equals("aaaa"));
        check("its name in the log", log.contains(I18n.tr("server.wayBack.created", Map.of("name", p.name()))));
        check("how to go back in the log", log.contains(I18n.tr("server.wayBack.howBack", Map.of("name", p.name()))));
        check("the data that would go back with it: MySQL only here",
                log.contains(I18n.tr("server.wayBack.dataInside", Map.of("paths", "/var/db/mysql"))) || !new java.io.File("/var/db/mysql").isDirectory());
        PackageWayBack.after(log::add, p);
        check("nothing changed: removed", !m.environments.containsKey(p.name()));
        check("  with its origin snapshot, no other clone using it", m.snapshots.isEmpty());
        check("  and the log says so", log.contains(I18n.tr("server.wayBack.notNeeded", Map.of("name", p.name()))));
        for (String own : new String[] { "zroot/ROOT/default@before-my-work", "zroot/ROOT/default@2026-12-29", "zroot/ROOT/default@auto-2026-12-29-10:20:30-0" }) {
            m.environments.put("somebodys", "-");
            m.origins.put("somebodys", own);
            m.snapshots.add(own);
            check("one born from a snapshot of the administrator's: it goes, " + own + " stays", PackageWayBack.remove("somebodys") == null && !m.environments.containsKey("somebodys") && m.snapshots.contains(own));
        }
    }

    static void pruned() {
        System.out.println("\n== Kept when packages changed, the oldest pruned ==");
        Pretend m = new Pretend();
        m.environments.put("default", "NR");
        m.environments.put("packages-before-2026-12-01-000000-guided", "-");
        m.environments.put("packages-before-2026-12-02-000000-guided", "NR");
        m.environments.put("packages-before-2026-12-03-000000-guided", "-");
        m.environments.put("packages-before-2026-12-04-000000-guided", "T");
        m.environments.put("packages-before-2026-12-05-000000-guided", "-");
        m.environments.put("before-patches-20261201", "-");
        PackageWayBack.system = m;
        List<String> log = new ArrayList<>();
        PackageWayBack.Prepared p = PackageWayBack.before(log::add, "maintenance");
        m.inventory = "bbbb";
        PackageWayBack.after(log::add, p);
        check("the new one kept", m.environments.containsKey(p.name()));
        // Four of its own that can go (the new one, 01, 03, 05; 02 and 04 are in use or for the next boot): the oldest
        check("the oldest of its own removed down to three that can go (" + m.environments.keySet() + ")",
                !m.environments.containsKey("packages-before-2026-12-01-000000-guided")
                && m.environments.containsKey("packages-before-2026-12-03-000000-guided")
                && m.environments.containsKey("packages-before-2026-12-05-000000-guided"));
        check("never the one in use, nor the one for the next boot",
                m.environments.containsKey("packages-before-2026-12-02-000000-guided")
                && m.environments.containsKey("packages-before-2026-12-04-000000-guided") && m.environments.containsKey("default"));
        check("never a name of another kind", m.environments.containsKey("before-patches-20261201"));
        check("the log names each one removed", log.contains(I18n.tr("server.wayBack.pruned",
                Map.of("name", "packages-before-2026-12-01-000000-guided", "keep", "3"))));
    }

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }
}
