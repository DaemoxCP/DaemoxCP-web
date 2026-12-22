package org.daemoxcp.web.system;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import org.daemoxcp.web.i18n.I18n;
import org.json.JSONObject;

/**
 * The protected packages the others' new versions depend on: updated BEFORE them, and unlocked while they are updated.
 *
 * <p>pkg never touches a locked package. When the new version of another package depends on it, pkg does not stop and
 * does not say so: it looks for something else that gives the same library, even when the locked one is up to date.
 * Measured on 22/12/2026 on a copy of a real server, on the "latest" branch with pkg 2.9.4: sqlite3 locked, and the plan
 * of PHP 8.4.28 installed "sqlite-icu", a second SQLite with the same files. "Update everything" stopped at PHP, every
 * time; fail2ban's installation (py312-sqlite3 needs sqlite3 too) stopped halfway for the same reason. With sqlite3
 * unlocked both plans are clean and do not touch it.
 *
 * <p>So the dependencies are asked of the catalogue ({@link #need}): what is older goes first, in its own step
 * ({@link #order}), and what is needed is unlocked for the time of the step or of the installation ({@link #installing})
 * and locked again, always.
 */
public final class PackageOrder {

    private PackageOrder() {}

    /** The key of the packages nobody protects among the steps: they are one step, without a name. */
    public static final String PLAIN = "";

    /** The dependencies are followed at most this many levels down: a limit, not a depth ever seen. */
    private static final int MAX_LEVELS = 25;

    /**
     * The installed packages, seen from here.
     *
     * @param older    protected, with a newer version in the catalogue, and allowed to be unlocked
     * @param current  protected, with nothing newer, and allowed to be unlocked
     * @param same     the others no plan changes: with nothing newer, or held back
     * @param plain    not protected, with a newer version
     */
    public record Installed(Set<String> older, Set<String> current, Set<String> same, Set<String> plain) {}

    /**
     * The protected packages that some new versions depend on.
     *
     * @param first  older than the catalogue: to be updated before
     * @param unlock up to date: only unlocked meanwhile, not changed
     */
    public record Need(Set<String> first, Set<String> unlock) {}

    /**
     * What is installed, from pkg's answers: {@code installed} as PackagePlan.installed(), {@code newer} as toUpgrade().
     * {@code reasonNotToUnlock} as PackagePlan.planFor's: null when the protected package can be unlocked. Pure.
     */
    public static Installed sort(Map<String, String[]> installed, Map<String, String> newer, Function<JSONObject, String> reasonNotToUnlock) {
        Set<String> older = new LinkedHashSet<>(), current = new LinkedHashSet<>(), same = new LinkedHashSet<>(), plain = new LinkedHashSet<>();
        for (Map.Entry<String, String[]> e : installed.entrySet()) {
            String n = e.getKey(), version = e.getValue()[0], to = newer.getOrDefault(n, version);
            boolean changes = newer.containsKey(n);
            if (!"1".equals(e.getValue()[1])) (changes ? plain : same).add(n);
            else if (reasonNotToUnlock.apply(new JSONObject().put("name", n).put("version", version).put("to", to)) != null) same.add(n);
            else (changes ? older : current).add(n);
        }
        return new Installed(older, current, same, plain);
    }

    /** What is installed now. */
    public static Installed installed(Function<JSONObject, String> reasonNotToUnlock) {
        return sort(PackagePlan.installed(), PackagePlan.toUpgrade(PackagePlan.readUpgradable().output()), reasonNotToUnlock);
    }

    /** From {@code pkg rquery '%n %dn'}, a line per dependency: name -> the names it depends on. Pure. */
    static Map<String, Set<String>> readDependencies(String output) {
        Map<String, Set<String>> r = new HashMap<>();
        for (String line : (output == null ? "" : output).split("\n")) {
            String[] c = line.trim().split(" ");
            if (c.length == 2 && PackagePlan.validName(c[0]) && PackagePlan.validName(c[1]))
                r.computeIfAbsent(c[0], k -> new LinkedHashSet<>()).add(c[1]);
        }
        return r;
    }

    /** The catalogue's dependencies, each package asked once: -U, the catalogue already downloaded, no network. */
    public static Function<Collection<String>, Map<String, Set<String>>> catalogue() {
        Map<String, Set<String>> known = new HashMap<>();
        return names -> {
            Map<String, Set<String>> r = new LinkedHashMap<>();
            List<String> ask = new ArrayList<>();
            for (String n : names) {
                if (known.containsKey(n)) r.put(n, known.get(n));
                else if (n.matches("[A-Za-z0-9][A-Za-z0-9_.+/-]*")) ask.add(n);
            }
            if (ask.isEmpty()) return r;
            Map<String, Set<String>> read = readDependencies(PackagePlan.run("pkg rquery -U '%n %dn' \"$@\" 2>/dev/null", 60,
                    ask.toArray(new String[0])).output());
            for (String n : ask) known.put(n, read.getOrDefault(n, Set.of()));
            // Everything read, not only the names asked: an origin (security/py-fail2ban) answers with its package's name.
            r.putAll(read);
            return r;
        };
    }

    /**
     * The protected packages that the new versions of {@code packages} depend on, directly or through packages that would
     * change or be installed with them. Never one of {@code packages}. Pure, given the dependencies.
     */
    public static Need need(Collection<String> packages, Installed here, Function<Collection<String>, Map<String, Set<String>>> dependencies) {
        Need found = new Need(new LinkedHashSet<>(), new LinkedHashSet<>());
        Set<String> seen = new HashSet<>(packages);
        Collection<String> ask = packages;
        for (int level = 0; level < MAX_LEVELS && !ask.isEmpty(); level++) {
            Set<String> next = new LinkedHashSet<>();
            for (Set<String> needs : dependencies.apply(ask).values())
                for (String d : needs) {
                    if (here.same().contains(d) || !seen.add(d)) continue;
                    // Up to date: it is not changed, so what it depends on is not either.
                    if (here.current().contains(d)) { found.unlock().add(d); continue; }
                    if (here.older().contains(d)) found.first().add(d);
                    next.add(d);
                }
            ask = next;
        }
        return found;
    }

    /**
     * The steps in the order that works: each one after those it needs, otherwise as they came. Two that need each other
     * stay as they came: each one's own plan takes the other with it. Pure.
     */
    public static List<String> order(List<String> steps, Map<String, Set<String>> needs) {
        LinkedHashSet<String> done = new LinkedHashSet<>();
        for (String s : steps) place(s, steps, needs, done, new HashSet<>());
        return new ArrayList<>(done);
    }

    private static void place(String step, List<String> steps, Map<String, Set<String>> needs, Set<String> done, Set<String> open) {
        if (done.contains(step) || !steps.contains(step) || !open.add(step)) return;
        for (String n : needs.getOrDefault(step, Set.of())) place(n, steps, needs, done, open);
        done.add(step);
    }

    /**
     * An installation from the panel: {@code work} (a {@code pkg install} of {@code packages}, names or origins) with the
     * protected packages they depend on unlocked meanwhile, the list on disk first, and locked again however it went.
     * Refused, with nothing changed, when one of them is older than the catalogue: it has to be updated first. The same
     * family's are not counted ({@code own}): an extension beside its PHP is pkg's to decide. Then the panel's rule, its
     * packages protected ({@link #lockRule}): until 22/12/2026 fail2ban stayed unprotected until the next start, and
     * "Update everything" waited for it to be protected by hand.
     *
     * @param turn the job's description, to take the package turn here; null when the caller holds it
     * @return null when the work ran, otherwise why it did not
     */
    public static String installing(List<String> packages, Predicate<String> own, String turn, Consumer<String> log, Runnable work) {
        String id = turn == null ? null : "install-" + System.currentTimeMillis();
        if (id != null) {
            String busy = PackageQueue.take(id, turn);
            if (busy != null) return busy;
        }
        List<String> toLockAgain = new ArrayList<>();
        boolean ran = false;
        try {
            Need need = need(packages, installed(x -> null), catalogue());
            need.first().removeIf(own);
            need.unlock().removeIf(own);
            if (!need.first().isEmpty()) return I18n.tr("server.packageOrder.updateFirst", Map.of("list", String.join(", ", need.first())));
            if (!need.unlock().isEmpty()) {
                String failed = PackageJobs.unlock(log, new ArrayList<>(need.unlock()), toLockAgain);
                if (failed != null) return failed;
            }
            ran = true;
            work.run();
            return null;
        } finally {
            PackageJobs.relock(log, toLockAgain);
            if (ran) lockRule.run();
            if (id != null) PackageQueue.release(id);
        }
    }

    /** The panel's packages protected after an installation, by who holds the turn; set at the panel's start (SystemApi). */
    public static volatile Runnable lockRule = () -> { };

    /** The protected packages that {@code packages} depend on, older or not: for who unlocks them itself (HostPhp). */
    static List<String> usedBy(List<String> packages) {
        Need need = need(packages, installed(x -> null), catalogue());
        List<String> r = new ArrayList<>(need.first());
        r.addAll(need.unlock());
        return r;
    }

    /** What stops an installation of {@code packages} before it starts, as {@link #installing} would say; null if nothing. */
    public static String notInstallable(List<String> packages) {
        Set<String> first = need(packages, installed(x -> null), catalogue()).first();
        return first.isEmpty() ? null : I18n.tr("server.packageOrder.updateFirst", Map.of("list", String.join(", ", first)));
    }
}
