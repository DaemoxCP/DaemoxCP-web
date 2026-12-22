package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.util.Shell;

import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.logging.Logger;

/**
 * The way back of a package job: a boot environment created BEFORE touching the packages (UPDATES-LIKE-MAIL.md,
 * stage 1; DaemoxCP Mail's, its finding 147: after a guided upgrade there was no boot environment, and an upgrade that
 * broke a service could only be chased forward).
 *
 * The rules:
 *  - on a system with boot environments (bectl check succeeds) the job does NOT start if the creation fails, the same
 *    choice as for FreeBSD's patches and the release jump;
 *  - on a system without them (UFS), the job goes ahead, and its log says so;
 *  - if in the end no package changed (a refused job, an empty plan), the boot environment just created is removed:
 *    otherwise the refusals would push out the real ways back;
 *  - if something changed, the last KEEP made before a package job are kept and the oldest removed. Never the one in
 *    use nor the one for the next boot. The snapshot it was born from is removed only if no other clone uses it.
 *
 * The prefix is its own: FreeBSD's patches ("before-patches-") and the release jump ("before-jump-") keep theirs, and
 * this class removes only names of its own form.
 */
public final class PackageWayBack {

    private PackageWayBack() {}

    private static final Logger LOGGER = Logger.getLogger(PackageWayBack.class.getName());

    static final String PREFIX = "packages-before-";
    static final int KEEP = 3;

    /** The names this class creates and can therefore remove: nothing else gets through. */
    static final java.util.regex.Pattern OWN = java.util.regex.Pattern.compile(
            "^packages-before-[0-9]{4}-[0-9]{2}-[0-9]{2}-[0-9]{6}-[a-z0-9-]{1,40}$");

    /**
     * The data that, if they sit inside the boot environment, go back with it: the sites, MySQL's databases, Kafka's
     * topics, the PHP jails. The log names those that do, so that nobody goes back without knowing.
     */
    static final List<String> DATA = List.of(VirtualHost.SITES_ROOT, "/var/db/mysql", "/var/db/kafka", "/usr/local/daemoxcp_php");

    /** What is known after before(): the name created ("" if none) and the packages' fingerprint. */
    public record Prepared(String name, String inventory) {}

    /** What the class asks of the system, when a test puts its own in place so that no real bectl runs. */
    interface System {
        Shell.Result answer(String script, int seconds, String... values);
    }

    /** null: the real system. */
    static volatile System system;

    /** A fixed script run by sh, with the values as its arguments "$1", "$2"...: never pasted into its text. */
    private static Shell.Result run(String script, int seconds, String... values) {
        System pretend = system;
        return pretend != null ? pretend.answer(script, seconds, values) : Shell.runShellWith(Duration.ofSeconds(seconds), script, values);
    }

    static String inventory() {
        return run("pkg query %n-%v 2>/dev/null | sort | sha256", 120).outputTrim();
    }

    /** The name of a new boot environment for the job 'kind', with the UTC time: alphabetical order is time order. */
    static String nameFor(String kind, ZonedDateTime when) {
        String k = (kind == null ? "job" : kind.toLowerCase(java.util.Locale.ROOT)).replaceAll("[^a-z0-9-]", "-");
        if (k.isEmpty()) k = "job";
        if (k.length() > 40) k = k.substring(0, 40);
        return PREFIX + when.withZoneSameInstant(ZoneOffset.UTC).format(DateTimeFormatter.ofPattern("yyyy-MM-dd-HHmmss")) + "-" + k;
    }

    /**
     * Before the job. Creates the boot environment and writes how to go back. Throws IllegalStateException if the
     * system has boot environments but the creation fails: the caller must not touch the packages.
     */
    public static Prepared before(Consumer<String> log, String kind) {
        String name = nameFor(kind, ZonedDateTime.now());
        String inv = inventory();
        if (!run("bectl check", 30).success()) {
            log.accept(I18n.tr("server.wayBack.unsupported"));
            return new Prepared("", inv);
        }
        Shell.Result c = run("bectl create \"$1\" 2>&1", 300, name);
        boolean listed = run("bectl list -H 2>/dev/null | cut -f1", 60).outputTrim().lines().anyMatch(name::equals);
        if (!c.success() || !listed) {
            // What bectl said goes to the panel's log only (r19); the job's log says that it failed and what is done
            LOGGER.warning("Way back " + name + " not created: " + (c.outputTrim().isEmpty() ? "exit " + c.exitCode() : c.outputTrim()));
            throw new IllegalStateException(I18n.tr("server.wayBack.failed", Map.of("name", name)));
        }
        log.accept(I18n.tr("server.wayBack.created", Map.of("name", name)));
        log.accept(I18n.tr("server.wayBack.howBack", Map.of("name", name)));
        List<String> inside = dataInside();
        if (!inside.isEmpty())
            log.accept(I18n.tr("server.wayBack.dataInside", Map.of("paths", String.join(", ", inside))));
        LOGGER.info("Way back created before a package job: " + name);
        return new Prepared(name, inv);
    }

    /**
     * After the job, however it ended. If no package changed, the boot environment just created is not needed and is
     * removed; otherwise the oldest ones are pruned.
     */
    public static void after(Consumer<String> log, Prepared p) {
        if (p == null || p.name().isEmpty()) return;
        if (!p.inventory().isEmpty() && p.inventory().equals(inventory())) {
            String err = destroy(p.name());
            log.accept(err == null ? I18n.tr("server.wayBack.notNeeded", Map.of("name", p.name()))
                                   : I18n.tr("server.wayBack.pruneFailed", Map.of("name", p.name())));
            if (err != null) LOGGER.warning("Way back " + p.name() + " not removed: " + err);
            return;
        }
        prune(log, KEEP);
    }

    /** Removes the oldest package boot environments, keeping the last 'keep'. */
    static void prune(Consumer<String> log, int keep) {
        List<String> own = new ArrayList<>();
        for (String line : run("bectl list -H 2>/dev/null", 60).outputTrim().split("\n")) {
            String[] f = line.split("\t");
            if (f.length < 2 || !OWN.matcher(f[0].trim()).matches()) continue;
            // N = in use now, R = at the next boot, T = only at the next boot: never touch them.
            if (f[1].contains("N") || f[1].contains("R") || f[1].contains("T")) continue;
            own.add(f[0].trim());
        }
        java.util.Collections.sort(own);
        for (int i = 0; i < own.size() - keep; i++) {
            String err = destroy(own.get(i));
            log.accept(err == null ? I18n.tr("server.wayBack.pruned", Map.of("name", own.get(i), "keep", String.valueOf(keep)))
                                   : I18n.tr("server.wayBack.pruneFailed", Map.of("name", own.get(i))));
            if (err != null) LOGGER.warning("Way back " + own.get(i) + " not removed: " + err);
        }
    }

    /**
     * Removes a boot environment created by this class, and the snapshot it was born from if no other clone uses it.
     * null if removed, otherwise the reason. It does not use "bectl destroy -o": after a promotion the origin snapshot
     * may belong to another boot environment.
     */
    static String destroy(String name) {
        if (!OWN.matcher(name).matches()) return "not a boot environment made before a package job";
        String root = run("zfs list -H -o name / 2>/dev/null", 30).outputTrim();
        String parent = root.contains("/") ? root.substring(0, root.lastIndexOf('/')) : "";
        String origin = parent.isEmpty() ? "" : run("zfs get -H -o value origin \"$1\"/\"$2\" 2>/dev/null", 30, parent, name).outputTrim();
        Shell.Result d = run("bectl destroy -F \"$1\" 2>&1", 300, name);
        if (!d.success()) return d.outputTrim().isEmpty() ? "exit " + d.exitCode() : d.outputTrim();
        if (origin.matches("[A-Za-z0-9_./:-]+@[A-Za-z0-9_.:-]+")) {
            String clones = run("zfs get -H -o value clones \"$1\" 2>/dev/null", 30, origin).outputTrim();
            if (clones.isEmpty() || "-".equals(clones)) run("zfs destroy \"$1\" 2>&1", 120, origin);
        }
        return null;
    }

    /** Which of the DATA sit inside the boot environment in use (that is, would go back with it). */
    static List<String> dataInside() {
        List<String> r = new ArrayList<>();
        String root = run("zfs list -H -o name / 2>/dev/null", 30).outputTrim();
        if (root.isEmpty()) return r;
        for (String path : DATA) {
            if (!new java.io.File(path).isDirectory()) continue;
            String ds = run("zfs list -H -o name \"$1\" 2>/dev/null", 30, path).outputTrim();
            if (ds.equals(root) || ds.startsWith(root + "/")) r.add(path);
        }
        return r;
    }
}
