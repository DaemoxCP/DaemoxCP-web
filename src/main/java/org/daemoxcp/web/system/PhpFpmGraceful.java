package org.daemoxcp.web.system;

import org.daemoxcp.web.util.FileText;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A reload of PHP-FPM lets each request in flight end (20/12/2026), on the server and in each PHP jail.
 *
 * <p>Every isolation of a site, every site moved between PHP versions and every change of a pool reloads PHP-FPM. With
 * the package's default ({@code process_control_timeout = 0}, commented out in its php-fpm.conf) the master ends its
 * children at once: a request in flight gets a 502 from nginx, and whatever it was writing stops halfway. Measured on a
 * test copy of a real server (PHP 8.4): a request working for 3 s, reloaded after 1 s, got 502 after 1.05 s. With
 * {@code process_control_timeout = 10s} the same request ended with 200 after 3.01 s, and a request asked during the
 * reload waited 1.71 s (the time the first one had left) and got 200. The rehearsal of the update from FreeBSD Web
 * Panel (try 14) and the real server's update each lost one request this way.
 *
 * <p>So php-fpm.conf's [global] section gets {@code process_control_timeout = 10s}: the package's commented line is
 * replaced by it, or it goes right after "[global]". A request longer than that is ended at 10 s, as before at once;
 * meanwhile new requests wait on the socket, none refused. The directive written by the owner (not commented, any
 * value) is a choice, and it stays. The new file is shown to php-fpm -t before it counts: on the server before it
 * replaces the old one, in a jail put back if refused. Only a refusal the old file does not get stops it: with no pool
 * (a server whose sites all left) php-fpm -t refuses both, and the line is written anyway. PHP-FPM is reloaded only
 * when it runs; that one reload is still the old master's, so it cuts what is in flight once, and every later one
 * waits. A reload now takes up to 10 s before the new master makes a new pool's socket: the isolation and the moves
 * wait up to 30 s for it (SiteUser.waitForSocket, SitePhp.socketWait).
 *
 * <p>Nothing changes and nothing is said when the directive is there already, so the second start after an update is
 * quiet.
 */
public final class PhpFpmGraceful {

    private static final Logger LOGGER = Logger.getLogger(PhpFpmGraceful.class.getName());

    private PhpFpmGraceful() {}

    static final String DIRECTIVE = "process_control_timeout";

    /** What goes into [global]. */
    static final List<String> LINES = List.of(
            "; Written by DaemoxCP Web: a reload of PHP-FPM lets each request in flight end, up to 10 s,"
                    + " instead of cutting it.",
            DIRECTIVE + " = 10s");

    /** PHP-FPM's program, on the server and in a jail. */
    static final String PHP_FPM = "/usr/local/sbin/php-fpm";

    /** The server's php-fpm.conf; a test's own. */
    static volatile Path hostConf = Path.of("/usr/local/etc/php-fpm.conf");

    /** php-fpm.conf inside a jail's folder. */
    static final String IN_JAIL = "usr/local/etc/php-fpm.conf";

    private static final Pattern SECTION = Pattern.compile("^\\s*\\[([^\\]]*)\\]\\s*(;.*)?$");
    private static final Pattern SET = Pattern.compile("^\\s*" + DIRECTIVE + "\\s*=.*$");
    private static final Pattern COMMENTED = Pattern.compile("^\\s*;\\s*" + DIRECTIVE + "\\s*=.*$");

    /**
     * The text with the directive in its [global] section, or null when nothing is to change: the directive is set
     * there already (ours, or the owner's choice), or there is no [global] section (not PHP-FPM's file as the package
     * writes it). The package's commented line is replaced; without one, the lines go right after "[global]". Pure.
     */
    static String withGrace(String text) {
        String[] lines = text.split("\n", -1);
        int global = -1, commented = -1;
        boolean inGlobal = false;
        for (int i = 0; i < lines.length; i++) {
            Matcher s = SECTION.matcher(lines[i]);
            if (s.matches()) {
                inGlobal = s.group(1).strip().equalsIgnoreCase("global");
                if (inGlobal && global < 0) global = i;
                continue;
            }
            if (!inGlobal) continue;
            if (SET.matcher(lines[i]).matches()) return null;
            if (commented < 0 && COMMENTED.matcher(lines[i]).matches()) commented = i;
        }
        if (global < 0) return null;
        List<String> out = new ArrayList<>(List.of(lines));
        if (commented >= 0) {
            out.remove(commented);
            out.addAll(commented, LINES);
        } else {
            out.addAll(global + 1, LINES);
        }
        return String.join("\n", out);
    }

    /** What runs a command on the server; tests replace it. A jail's commands go through PhpJails.run. */
    interface Runner { boolean run(String... cmd); }
    static volatile Runner runner = cmd -> org.daemoxcp.web.util.Shell.run(Duration.ofSeconds(60), cmd).success();

    /** The file with the panel's time, in place of another somebody chose too. Pure. */
    static String panels(String text) {
        String t = withGrace(text);
        return HandEdits.replaced(t == null ? text : t, "global", DIRECTIVE + "\\s*=.*", DIRECTIVE + "\\s*=\\s*10s?(\\s*;.*)?", LINES.get(1));
    }

    static HandEdits.Place place() {
        return HandEdits.Place.change("php-grace", hostConf, t -> t == null ? null : panels(t), () -> write(PhpFpmGraceful::withGrace)).before(() -> write(PhpFpmGraceful::panels))
                .service("php_fpm").since(Redrawn.BEFORE);
    }

    /** The same in a jail: the line of the directive. */
    static HandEdits.Place place(String version) {
        Path root = PhpJails.path(version), f = root.resolve(IN_JAIL);
        return HandEdits.Place.elsewhere("php-grace:" + version, f.toString(), () -> JailFiles.isFile(root, f) ? said(JailFiles.read(root, f)) : null, () -> {
            String text = JailFiles.isFile(root, f) ? JailFiles.read(root, f) : null;
            return text == null ? null : said(panels(text));
        }, () -> jailAtBoot(version, PhpFpmGraceful::withGrace)).before(() -> jailAtBoot(version, PhpFpmGraceful::panels)).since(Redrawn.BEFORE);
    }

    /** The lines that set the directive. */
    private static String said(String text) {
        return text.lines().filter(l -> SET.matcher(l).matches()).map(String::strip).collect(java.util.stream.Collectors.joining("\n"));
    }

    /** At every start (RootPartStart.bootRepairs), as root: the server's PHP-FPM, if it is installed and it is the sites'. */
    public static void ensureAtBoot() {
        if (SitesToJails.theirPhp()) return;    // no site runs on it
        HandEdits.tend(place());
    }

    private static void write(java.util.function.UnaryOperator<String> with) {
        try {
            Path f = hostConf;
            if (!Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) return;
            String before = FileText.read(f), after = with.apply(before);
            if (after == null || after.equals(before)) return;
            AtomicBoolean both = new AtomicBoolean();
            // The new file shown to php-fpm -t first (-y: that file); refused while the old one passes, the old one
            // stays untouched.
            String refused = AtomicReplace.textKeepingRightsIf(f, after, "rw-r--r--", tmp -> {
                if (runner.run(PHP_FPM, "-t", "-y", tmp.toString())) return null;
                if (runner.run(PHP_FPM, "-t", "-y", f.toString()))
                    return "php-fpm -t refuses it, and accepts the file of before";
                both.set(true);
                return null;
            });
            if (refused != null) {
                LOGGER.warning("[PhpFpmGraceful] NOT changed: " + f + " with " + DIRECTIVE + ": " + refused
                        + "; it stays as it was");
                return;
            }
            boolean running = runner.run("/usr/sbin/service", "php_fpm", "status");
            boolean reloaded = running && runner.run("/usr/sbin/service", "php_fpm", "reload");
            LOGGER.info("[PhpFpmGraceful] DONE: " + f + ": a reload of PHP-FPM lets each request in flight end, up to"
                    + " 10 s (" + DIRECTIVE + ")" + (both.get() ? ", php-fpm -t refusing the file of before too" : "")
                    + (reloaded ? ", PHP-FPM reloaded" : running ? "; PHP-FPM NOT reloaded now, it reads it at its"
                    + " next reload" : "; PHP-FPM is not running, it reads it when it starts"));
        } catch (Throwable t) {
            LOGGER.warning("[PhpFpmGraceful] not applied: " + t.getMessage());
        }
    }

    /**
     * A jail's php-fpm.conf (PhpJails: at its making, and at every start), through JailFiles: nothing a jail's root
     * left in its folder is followed. True when written. When the jail runs, the new file is shown to php-fpm -t in it,
     * and put back if refused while the old one passes.
     */
    static boolean inJail(String version, boolean jailRuns) throws IOException { return inJail(version, jailRuns, PhpFpmGraceful::withGrace); }

    private static boolean inJail(String version, boolean jailRuns, java.util.function.UnaryOperator<String> with) throws IOException {
        Path root = PhpJails.path(version), f = root.resolve(IN_JAIL);
        if (!JailFiles.isFile(root, f)) return false;
        String before = JailFiles.read(root, f);
        String after = with.apply(before);
        if (after == null || after.equals(before)) return false;
        JailFiles.replace(root, f, after, "rw-r--r--");
        if (jailRuns && !testInJail(version)) {
            JailFiles.replace(root, f, before, "rw-r--r--");
            if (testInJail(version))
                throw new IOException("php-fpm -t refuses it in the jail, and accepts the file of before: put back");
            JailFiles.replace(root, f, after, "rw-r--r--");
        }
        return true;
    }

    private static boolean testInJail(String version) {
        return PhpJails.run(Duration.ofSeconds(60), "/usr/sbin/jexec", PhpJails.jailName(version), PHP_FPM, "-t")
                .success();
    }

    /** At every start, in PhpJails' thread once the jails run: each jail's PHP-FPM, reloaded when it runs. */
    static void jailsAtBoot() {
        for (String v : PhpJails.present()) HandEdits.tend(place(v));
    }

    private static void jailAtBoot(String v, java.util.function.UnaryOperator<String> with) {
        try {
            boolean runs = PhpJails.running(v);
            if (!inJail(v, runs, with)) return;
            String jail = PhpJails.jailName(v);
            boolean fpm = runs && PhpJails.run(Duration.ofSeconds(30), "/usr/sbin/jexec", jail, "/usr/sbin/service",
                    "php_fpm", "status").success();
            boolean reloaded = fpm && PhpJails.run(Duration.ofSeconds(60), "/usr/sbin/jexec", jail,
                    "/usr/sbin/service", "php_fpm", "reload").success();
            LOGGER.info("[PhpFpmGraceful] DONE: PHP " + v + "'s jail: a reload of PHP-FPM lets each request in"
                    + " flight end, up to 10 s (" + DIRECTIVE + ")" + (reloaded ? ", PHP-FPM reloaded" : fpm
                    ? "; PHP-FPM NOT reloaded now, it reads it at its next reload"
                    : "; its PHP-FPM is not running, it reads it when it starts"));
        } catch (IOException | RuntimeException e) {
            LOGGER.warning("[PhpFpmGraceful] PHP " + v + "'s jail not changed: " + e.getMessage());
        }
    }
}
