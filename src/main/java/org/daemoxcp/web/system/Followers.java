package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.DnsSetup.Check;
import org.daemoxcp.web.system.DnsSetup.State;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/**
 * What a web server's DNS and time zone have around them, for {@link DnsSetup} (29/12/2026): PHP's jails, each with its own
 * /etc/resolv.conf and /etc/localtime, and the sites' files that name the servers nginx asks. Until now a jail kept the ones
 * of the day it was made: after a change of the server's DNS a site's PHP could find no name at all.
 */
public final class Followers {

    private static final Logger LOGGER = Logger.getLogger(Followers.class.getName());

    static final Path STATE = Path.of("/var/db/daemoxcp-web");
    static final String CONF = "daemoxcp-web.conf";
    static Path localtime = Path.of("/etc/localtime");

    /** The servers the sites' files were last drawn with; null outside the panel, which is the one that draws them. */
    private static volatile List<String> drawnWith;

    private Followers() {}

    static void put(Path file, String text) throws IOException { AtomicReplace.textKeepingRights(file, text, "rw-r--r--"); }

    static void begin() { }

    static String more(DnsChoice c) { return ""; }

    /** Each PHP jail with the server's DNS and time zone. */
    static void follow() {
        for (String v : PhpJails.present()) {
            Path jail = PhpJails.path(v);
            try {
                List<String> brought = new ArrayList<>();
                if (dns(jail)) brought.add("DNS");
                if (zone(jail)) brought.add("time zone");
                if (!brought.isEmpty()) LOGGER.info("[Dns] DONE: PHP " + v + "'s jail has the server's " + String.join(" and ", brought));
            } catch (IOException e) {
                LOGGER.warning("[Dns] PHP " + v + "'s jail still has the DNS or the time zone of before: " + e.getMessage());
            }
        }
    }

    private static boolean dns(Path jail) throws IOException {
        Path to = jail.resolve("etc/resolv.conf");
        String text = DnsSetup.read(DnsSetup.resolvConf);
        if (text.isBlank() || JailFiles.isFile(jail, to) && JailFiles.read(jail, to).equals(text)) return false;
        JailFiles.replace(jail, to, text, "rw-r--r--");
        return true;
    }

    /** The server's /etc/localtime is a link to a zone's file, or a copy of one: the jail gets a copy, which needs nothing else there. */
    private static boolean zone(Path jail) throws IOException {
        if (!Files.isRegularFile(localtime)) return false;
        Path to = jail.resolve("etc/localtime");
        byte[] want = Files.readAllBytes(localtime);
        if (JailFiles.isFile(jail, to) && Arrays.equals(want, JailFiles.readBytes(jail, to))) return false;
        // The rights PhpJails.readable gives it at each start: with others, the next start would have something to do.
        JailFiles.replace(jail, to, want, "rw-r--r--", -1);
        return true;
    }

    /** What reads the clock for its work, on the server and in PHP's jails: in a new time zone it starts again. */
    static List<TimeSetup.Reader> readers() {
        List<TimeSetup.Reader> out = new ArrayList<>();
        for (String s : List.of("syslogd", "cron", "fail2ban")) out.add(new TimeSetup.Reader(s, s, "onerestart"));
        for (String v : PhpJails.present()) if (PhpJails.running(v)) out.add(new TimeSetup.Reader("cron (PHP " + v + ")", "cron", "onerestart", "/usr/sbin/jexec", PhpJails.jailName(v)));
        return out;
    }

    static void look(DnsChoice want, boolean own, List<Check> out) {
        for (String v : PhpJails.present()) {
            if (!PhpJails.running(v)) continue;
            boolean found = finds(v);
            out.add(new Check(found ? State.OK : State.BAD, I18n.tr(found ? "dns.look.php" : "dns.look.php.not", Map.of("version", v))));
        }
    }

    /** Asked again for as long as the server itself: one answer lost is no fault of the change. */
    private static boolean finds(String version) {
        long end = System.nanoTime() + DnsSetup.patience.toNanos();
        while (true) {
            if (DnsSetup.runner.run(Duration.ofSeconds(20), "/usr/sbin/jexec", PhpJails.jailName(version), "/usr/bin/getent", "hosts", DnsSetup.NAME).success()) return true;
            if (System.nanoTime() > end) return false;
            DnsSetup.rest();
        }
    }

    /** The sites' files name the servers nginx asks for a certificate's state: drawn again. In the menu, left to the panel. */
    static void changed() {
        List<String> was = drawnWith, now = DnsChoice.named(DnsSetup.read(DnsSetup.resolvConf));
        if (was == null || was.equals(now)) return;
        drawnWith = now;
        SiteConfig.ensureAtBoot();
    }

    /** The jails with packages of their own: PHP's that are running (pkg -j looks into those only). */
    static List<String> packageJails() {
        List<String> out = new ArrayList<>();
        for (String v : PhpJails.present()) if (PhpJails.running(v)) out.add(PhpJails.jailName(v));
        return out;
    }

    /** At the panel's start, after the sites' files; then every minute, for a change that was not made here (the menu, the network, a hand). */
    public static void start() {
        DnsSetup.undoCut();
        TimeSetup.finishCut();
        drawnWith = DnsChoice.named(DnsSetup.read(DnsSetup.resolvConf));
        ScheduledExecutorService s = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "dns-watch");
            t.setDaemon(true);
            return t;
        });
        s.scheduleWithFixedDelay(Followers::watch, 5, 60, TimeUnit.SECONDS);
    }

    private static void watch() {
        try {
            // A change made in the menu, its window closed halfway: not left so until the panel's next start.
            DnsSetup.undoCut();
            TimeSetup.finishCut();
            if (DnsSetup.busy()) return;
            follow();
            changed();
        } catch (Throwable t) {
            LOGGER.warning("[Dns] not looked at: " + t);
        }
    }
}
