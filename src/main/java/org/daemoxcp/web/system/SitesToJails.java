package org.daemoxcp.web.system;

import org.daemoxcp.web.util.Shell;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * Every site of before into the jails, and back (PHP-JAILS.md stage 3, 30/11/2026): a guided step on the PHP page, the
 * owner's choice, not the panel's start (on the production server an upgrade of the panel would otherwise also download
 * a jail and restart MySQL).
 *
 * <p>Forward: the default version's jail made if it is not there (PhpJails.make, the job holds the package turn); the
 * panel's setting {@code php_sites_in_jails} set, so from then on a new site goes straight to the default version's jail
 * (SiteUser.isolate) and the host's PHP is no longer a choice (SitePhp.place); each site whose PHP runs on the host
 * moved to "Default" one at a time (SitePhp.place: no request lost), the sites counted again until none is left; then
 * the host's PHP-FPM switched off and stopped (the owner's choice 4). A site that does not move stays on the host, the
 * setting goes back and the host's PHP-FPM stays on. With no site on the host it only finishes: the setting and the
 * host's PHP-FPM, as on a server with no site yet.
 *
 * <p>Back, while the host's PHP packages are there (stage 7 removes them): the host's PHP-FPM switched on and started
 * and the setting cleared, then every site in a jail moved to the host's PHP, counted again the same way. Each site's
 * own choice is replaced by "host".
 */
public final class SitesToJails {

    private static final Logger LOGGER = Logger.getLogger(SitesToJails.class.getName());

    private SitesToJails() {}

    static final String MOVED = "php_sites_in_jails";

    /** What the steps use; tests replace them. */
    static BiFunction<String, PhpJails.Log, String> makeJail = PhpJails::make;
    interface Place { String place(String site, String choice, PhpJails.Log log); }
    static Place place = SitePhp::place;
    static Function<String, String> placement = SitePhp::placement;
    static PhpJails.Runner runner = (t, env, cmd) -> Shell.run(t, cmd);

    static boolean step(PhpJails.Log log, String... cmd) {
        log.line("$ " + String.join(" ", cmd));
        Shell.Result r = runner.run(Duration.ofMinutes(1), null, cmd);
        if (!r.outputTrim().isEmpty()) log.line(r.outputTrim());
        return r.success();
    }

    /** True once every site has been moved (the setting): new sites go to the default version's jail. */
    public static boolean moved() {
        return "1".equals(SitePhp.settings.get(MOVED));
    }

    /** The start of the answer when the sites' folder could not be read. */
    static final String NOT_READ = "the sites' folder could not be read:";

    /** The sites whose PHP is the host's; null when the sites' folder could not be read (never "none" then). */
    public static List<String> onHost() {
        // Null when the sites' folder could not be read: until 18/12/2026 it was "none", and the move to the jails
        // moved nothing, found no site left on the host's PHP and stopped its PHP-FPM under the sites still on it.
        List<String> sites = VirtualHost.inventoryRead();
        if (sites == null) return null;
        List<String> out = new ArrayList<>();
        for (String s : sites) if ("".equals(placement.apply(s))) out.add(s);
        return out;
    }

    /** The sites whose PHP runs in a jail. */
    public static List<String> inJails() {
        // Null when the sites' folder could not be read, as onHost.
        List<String> sites = VirtualHost.inventoryRead();
        if (sites == null) return null;
        List<String> out = new ArrayList<>();
        for (String s : sites) {
            String at = placement.apply(s);
            if (at != null && !at.isEmpty()) out.add(s);
        }
        return out;
    }

    /** True when the host's PHP-FPM runs. */
    public static boolean hostFpmOn() {
        return runner.run(Duration.ofSeconds(15), null, "/usr/sbin/service", "php_fpm", "status").success();
    }

    /** The Home's PHP-FPM actions, service_manager.sh's numbers: 1 start, 2 restart, 3 reload, 4 stop, 5 status. */
    static final java.util.Map<Integer, String> HOME_ACTIONS = java.util.Map.of(1, "start", 2, "restart", 3, "reload", 4, "stop", 5, "status");

    /** The versions whose jail holds sites' pools. */
    static List<String> versionsWithSites() {
        List<String> out = new ArrayList<>();
        for (String v : PhpJails.present()) if (!PhpJails.pools(v).isEmpty()) out.add(v);
        return out;
    }

    /**
     * The Home's PHP-FPM once every site has moved (the server's is off on purpose, and would show "stopped" and be
     * started for nothing): the action in each jail that holds sites, true when each succeeded, for "status" when each
     * runs. With no site yet, "status" is the default version's jail, where the next site goes, and the others have
     * nothing to do.
     */
    public static boolean homeFpm(int action) {
        String a = HOME_ACTIONS.get(action);
        if (a == null) return false;
        List<String> versions = versionsWithSites();
        if (versions.isEmpty()) return !a.equals("status") || PhpJails.running(PhpJails.defaultVersion());
        boolean ok = true;
        for (String v : versions)
            ok &= runner.run(Duration.ofMinutes(1), null, "/usr/sbin/jexec", PhpJails.jailName(v), "/usr/sbin/service", "php_fpm", a).success();
        if (!a.equals("status")) LOGGER.info("[SitesToJails] the Home's PHP-FPM " + a + " in the jails of " + versions + ": " + (ok ? "done" : "failed"));
        return ok;
    }

    /** How many times the sites are counted again: a site whose making began before the setting may land late. */
    static final int ROUNDS = 3;

    /**
     * The sites that {@code which} lists moved to {@code choice}, counted again after each round (a site made while
     * the others move lands where the setting said when its making began); those that refused named in {@code failed}.
     */
    static int moveAll(Supplier<List<String>> which, String choice, List<String> failed, PhpJails.Log log) {
        List<String> refused = new ArrayList<>();
        int n = 0;
        for (int round = 0; round < ROUNDS; round++) {
            List<String> now = which.get();
            if (now == null) break;
            List<String> sites = new ArrayList<>(now);
            sites.removeAll(refused);
            if (sites.isEmpty()) break;
            for (String s : sites) {
                log.line("== " + (++n) + ": " + s);
                String why = place.place(s, choice, log);
                if (why != null) {
                    refused.add(s);
                    failed.add(s + " (" + why + ")");
                    log.line("NOT moved: " + s + ": " + why + " (it stays where it was)");
                }
            }
        }
        return n;
    }

    /**
     * Forward: null when every site runs in a jail and the host's PHP-FPM is off, otherwise what is left and why.
     * Once the jail is ready the setting is set first, so a site made while the others move goes to the jail
     * (SiteUser.isolate); if a site stays on the host the setting goes back and the host's PHP-FPM stays on.
     */
    public static synchronized String forward(PhpJails.Log log) {
        String def = PhpJails.defaultVersion();
        if (PhpJails.pkgName(def) == null) return "no default PHP version (the host has no PHP and none was chosen)";
        log.line("== Every site to the jails: Default is PHP " + def);
        if (!PhpJails.present().contains(def) || PhpJails.withoutPhp(def)) {
            String why = makeJail.apply(def, log);
            if (why != null) return "PHP " + def + "'s jail was not made: " + why;
        }
        SitePhp.settings.set(MOVED, "1");
        List<String> failed = new ArrayList<>();
        int n = moveAll(SitesToJails::onHost, "default", failed, log);
        List<String> left = onHost();
        if (left == null) {
            SitePhp.settings.set(MOVED, "0");
            return NOT_READ + " which sites are still on the host's PHP is not known, its PHP-FPM left running";
        }
        if (!left.isEmpty()) {
            SitePhp.settings.set(MOVED, "0");
            return "still on the host's PHP, its PHP-FPM left running: " + (failed.isEmpty() ? String.join(", ", left) : String.join("; ", failed));
        }
        // None is left on the host's PHP: its PHP-FPM switched off, then stopped (choice 4), and checked. Once rc.conf
        // says NO, rc's "stop" says "Cannot 'stop'", exits 0 and stops nothing (measured): "onestop" does; "status"
        // answers either way.
        if (!step(log, "/usr/sbin/sysrc", "php_fpm_enable=NO")) return "PHP-FPM not switched off in rc.conf";
        if (hostFpmOn()) {
            step(log, "/usr/sbin/service", "php_fpm", "onestop");
            if (hostFpmOn()) return "the host's PHP-FPM did not stop (every site runs in a jail all the same)";
        }
        ServiceLogs.rotationQuietly();   // the host's PHP-FPM log: nobody writes it any more
        log.line("== DONE: sites moved: " + n + "; every site runs in a jail; the host's PHP-FPM stopped and off");
        LOGGER.info("[SitesToJails] DONE: sites moved to the jails: " + n + "; the host's PHP-FPM off");
        return null;
    }

    /** The panel's setting of the default version (PhpJails.defaultVersion: empty means the host's PHP). */
    static final String DEFAULT = "php_default_version";

    /** The setting of a server whose sites have been in the jails from the first: the PHP installed on it, if any, is not theirs. */
    static final String FRESH = "php_jails_fresh";

    static boolean fresh() { return "1".equals(SitePhp.settings.get(FRESH)); }

    /** True when the panel, or the FreeBSD Web Panel it comes from, put PHP on this server or in its jail; a test's own. */
    static java.util.function.BooleanSupplier phpByPanel = () -> org.daemoxcp.web.Main.dbManager == null || org.daemoxcp.web.Main.dbManager.isServiceInstalled("php");

    /**
     * True when a PHP on the server itself is somebody's, for something of their own: the sites have always run in the jails, or
     * the panel has not put any PHP yet and no site runs on this one. What the panel does to the server's PHP it does for
     * the sites on it (its reload, its OPcache's walls, its log's rights and rotation, its packages' locks): of this one
     * nothing is touched (30/12/2026: until then its php-fpm.conf got the panel's line, its scan folder the panel's file, and
     * its packages were locked, from the moment nginx was installed).
     */
    public static boolean theirPhp() {
        if (fresh()) return true;
        if (phpByPanel.getAsBoolean() || moved()) return false;
        List<String> on = onHost();
        return on != null && on.isEmpty();
    }

    /**
     * At the panel's start: a server installed before 29/12/2026 that has never had a PHP of its own gets the setting too, so
     * that one installed there later is not taken for the sites'. Not one whose PHP was removed from the PHP page, which
     * can install it again.
     */
    static void markFresh() {
        if (!moved() || fresh() || !PhpJails.installedVersion().isEmpty() || !HostPhp.recorded(HostPhp.PACKAGES).isEmpty()) return;
        SitePhp.settings.set(FRESH, "1");
        LOGGER.info("[SitesToJails] DONE: this server's sites have only ever run in PHP's jails");
    }

    /** The version a new server's sites get (PHP-JAILS.md choice 3: 8.4); the owner changes it from the PHP page. */
    public static final String FRESH_DEFAULT = "8.4";

    /**
     * A new server (PHP-JAILS.md stage 7, the console's step 3): no PHP on the host, ever. The default version written,
     * its jail made (FreeBSD's base and PHP's packages, the panel's own extensions and php.ini), and every site to come
     * sent there. null when done, otherwise why not. A server whose sites run on its own PHP is left to the PHP page's step; a
     * PHP somebody installed there for something of their own stays as it is, and no site runs on it (29/12/2026: the
     * installation stopped at it, and could never be finished).
     */
    public static synchronized String fresh(PhpJails.Log log) {
        String own = PhpJails.hostVersion();
        List<String> on = own.isEmpty() ? List.of() : onHost();
        if (on == null || !on.isEmpty()) return "this server's sites run on its own PHP " + own + ": they move to the jails from the PHP page";
        SitePhp.settings.set(FRESH, "1");
        String def = PhpJails.defaultVersion();
        if (PhpJails.pkgName(def) == null) def = FRESH_DEFAULT;
        SitePhp.settings.set(DEFAULT, def);
        // One an earlier installation left without PHP in it is made again (PhpJails.make).
        if (!PhpJails.present().contains(def) || PhpJails.withoutPhp(def)) {
            String why = makeJail.apply(def, log);
            if (why != null) return "PHP " + def + "'s jail was not made: " + why;
        }
        SitePhp.settings.set(MOVED, "1");
        log.line("== DONE: PHP " + def + " is the default, in its jail; every site will run there");
        LOGGER.info("[SitesToJails] DONE: a new server, PHP " + def + " in its jail as the default");
        return null;
    }

    /**
     * The default version changed (PHP-JAILS.md stage 4): null when every site on "Default" runs in the new version's
     * jail, otherwise what went wrong. The sites on "Default" follow it, moved one at a time (SitePhp.place: no request
     * lost); if one does not move, the default of before is put back and the sites already moved go back with it, so
     * that "Default" is one version for every site. New sites go to the new default from then on.
     */
    public static synchronized String changeDefault(String version, PhpJails.Log log) {
        if (PhpJails.pkgName(version) == null) return "not a PHP version: " + version;
        if (!PhpJails.present().contains(version) || !PhpJails.running(version)) return "PHP " + version + "'s jail is not ready: install it first";
        String before = PhpJails.defaultVersion(), setting = SitePhp.settings.get(DEFAULT);
        if (version.equals(before)) {
            SitePhp.settings.set(DEFAULT, version);
            log.line("== PHP " + version + " is the default already");
            return null;
        }
        List<String> onDefault = new ArrayList<>();
        for (String s : VirtualHost.inventory()) if ("default".equals(SitePhp.choice(s))) onDefault.add(s);
        log.line("== The default version: PHP " + before + " -> PHP " + version + "; sites on Default: " + onDefault.size());
        SitePhp.settings.set(DEFAULT, version);
        List<String> moved = new ArrayList<>();
        int n = 0;
        for (String s : onDefault) {
            log.line("== " + (++n) + "/" + onDefault.size() + ": " + s);
            String why = place.place(s, "default", log);
            if (why == null) {
                moved.add(s);
                continue;
            }
            log.line("NOT moved: " + s + ": " + why + ". The default goes back to PHP " + before + ", and the sites moved with it");
            SitePhp.settings.set(DEFAULT, setting);
            List<String> stuck = new ArrayList<>();
            for (String m : moved) {
                String back = place.place(m, "default", log);
                if (back != null) stuck.add(m + " (" + back + ")");
            }
            return s + " did not move (" + why + "): the default is PHP " + before + " again"
                    + (stuck.isEmpty() ? "" : "; NOT back to it: " + String.join("; ", stuck));
        }
        log.line("== DONE: PHP " + version + " is the default; sites moved: " + moved.size());
        LOGGER.info("[SitesToJails] DONE: the default version PHP " + before + " -> PHP " + version + "; sites moved: " + moved.size());
        return null;
    }

    /**
     * Back: null when every site runs on the host's PHP again, otherwise what is left and why. The host's PHP-FPM on
     * and the setting cleared before anyone moves, so a site made meanwhile goes to the host.
     */
    public static synchronized String back(PhpJails.Log log) {
        if (PhpJails.hostVersion().isEmpty()) return "the host has no PHP any more: there is no way back to it";
        log.line("== Every site back to the host's PHP " + PhpJails.hostVersion());
        if (!step(log, "/usr/sbin/sysrc", "php_fpm_enable=YES")) return "PHP-FPM not switched on in rc.conf";
        if (!hostFpmOn() && (!step(log, "/usr/sbin/service", "php_fpm", "start") || !hostFpmOn())) {
            step(log, "/usr/sbin/sysrc", "php_fpm_enable=NO");
            return "the host's PHP-FPM did not start (switched off again; every site stays in its jail)";
        }
        SitePhp.settings.set(MOVED, "0");
        ServiceLogs.rotationQuietly();   // the host's PHP-FPM writes its log again
        List<String> failed = new ArrayList<>();
        int n = moveAll(SitesToJails::inJails, "host", failed, log);
        List<String> left = inJails();
        if (left == null) return NOT_READ + " which sites are still in a jail is not known";
        if (!left.isEmpty())
            return "still in a jail: " + (failed.isEmpty() ? String.join(", ", left) : String.join("; ", failed));
        log.line("== DONE: sites back on the host's PHP: " + n);
        LOGGER.info("[SitesToJails] DONE: sites back on the host's PHP: " + n);
        return null;
    }
}
