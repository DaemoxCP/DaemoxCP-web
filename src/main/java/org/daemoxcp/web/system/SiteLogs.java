package org.daemoxcp.web.system;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.logging.Logger;

/**
 * The sites' logs rotated (VHOST-OVERHAUL.md stage 1, 01/12/2026): until then nothing rotated them, and a site's access
 * log grew for ever. One file of the panel's for newsyslog ({@code /usr/local/etc/newsyslog.conf.d/daemoxcp-sites.conf},
 * included by FreeBSD's newsyslog.conf), an entry for each log of each site with its own user: every night, fourteen kept,
 * compressed. nginx's two logs with a USR1 to nginx's master, which reopens them and gives them to its workers' user
 * ({@code www}, the group and 640 kept), so newsyslog makes the new one {@code www:<site's user>} 640 at once, as nginx
 * leaves it. Its workers open them again too, each by its name and as www: they must be able to enter logs/
 * (SiteUser.LOGS_MODE). Until 28/12/2026 they could not ("Permission denied" at every rotation, found on a real server):
 * they went on writing in the file just taken away, and a site's visits were lost from midnight to nginx's next reload
 * (NightRotationTest). logs/ is root's and not the site's to write in, and since stage 2 of SITE-JAIL-BOUNDARY.md
 * (security review of 01/12/2026, F16, F46) no jail sees it any more. nginx's own logs and PHP-FPM's: ServiceLogs.
 *
 * <p>The site's own two logs, {@code site_logs/php_errors.log} and {@code site_logs/cron.log}, are rotated by newsyslog
 * run as the site's user (its {@code -r}: measured on the VM, it rotates and compresses as that user), never as root:
 * site_logs/ is the site's folder, and its PHP's jail writes in it. Each site has its own file, root's, which its user
 * reads and cannot change ({@code /usr/local/etc/daemoxcp-site-logs/<site>.conf}), and a line in
 * {@code /usr/local/etc/cron.d/daemoxcp-site-logs} runs it every hour as that user (newsyslog's own times decide: every
 * night, fourteen kept, compressed; no signal, PHP and the cron's runs open them at each write). Written again at every
 * start and when a site is made or deleted; the second time, nothing.
 */
public final class SiteLogs {

    private static final Logger LOGGER = Logger.getLogger(SiteLogs.class.getName());

    private SiteLogs() {}

    static Path conf = Path.of("/usr/local/etc/newsyslog.conf.d/daemoxcp-sites.conf");
    /** The sites' own files for newsyslog, one per site, root's, each read by newsyslog run as its site's user. */
    static Path siteConfs = Path.of("/usr/local/etc/daemoxcp-site-logs");
    /** cron's file that runs them, each as its site's user. */
    static Path cronFile = Path.of("/usr/local/etc/cron.d/daemoxcp-site-logs");
    static final int KEEP = 14;
    static final String NGINX_PID = "/var/run/nginx.pid";

    /** A site and its own user. */
    record Site(String domain, String user) {}

    /** newsyslog's file for these sites. Pure. */
    static String text(Path sitesRoot, List<Site> sites) {
        StringBuilder sb = new StringBuilder("# Written by DaemoxCP Web: the sites' logs, rotated every night, " + KEEP + " kept (VHOST-OVERHAUL.md).\n"
                + "# logfilename\t\t[owner:group]\tmode\tcount\tsize\twhen\tflags\t[/pid_file]\t[sig_num]\n");
        for (Site s : sites) {
            Path logs = sitesRoot.resolve(s.domain()).resolve("logs");
            for (String nginxLog : List.of(s.domain() + ".access.log", s.domain() + ".error.log"))
                sb.append(logs.resolve(nginxLog)).append("\twww:").append(s.user()).append("\t640\t").append(KEEP)
                        .append("\t*\t@T00\tJ\t").append(NGINX_PID).append("\t30\n");
        }
        return sb.toString();
    }

    /**
     * A site's own file for newsyslog, run as its user: its two logs in site_logs/, no owner (newsyslog as the site's
     * user makes the new log its user's own), 640, every night, fourteen kept, bzip2, no signal. Pure.
     */
    static String siteText(Path sitesRoot, Site s) {
        StringBuilder sb = new StringBuilder("# Written by DaemoxCP Web: " + s.domain() + "'s own logs, rotated by newsyslog run as "
                + s.user() + " (" + cronFile + "), " + KEEP + " kept (SITE-JAIL-BOUNDARY.md).\n"
                + "# logfilename\t\t[owner:group]\tmode\tcount\tsize\twhen\tflags\n");
        Path own = sitesRoot.resolve(s.domain()).resolve(SiteUser.SITE_LOGS);
        for (String log : SiteUser.SITE_LOG_NAMES)
            sb.append(own.resolve(log)).append("\t\t640\t").append(KEEP).append("\t*\t@T00\tJN\n");
        return sb.toString();
    }

    /** cron's file: each site's newsyslog every hour, as its user. Pure. */
    static String cronText(List<Site> sites) {
        StringBuilder sb = new StringBuilder("# Written by DaemoxCP Web: each site's own logs rotated by newsyslog run as the site's user"
                + " (SITE-JAIL-BOUNDARY.md).\nSHELL=/bin/sh\nPATH=/sbin:/bin:/usr/sbin:/usr/bin\n");
        for (Site s : sites)
            sb.append("0\t*\t*\t*\t*\t").append(s.user()).append("\t/usr/sbin/newsyslog -r -f ").append(siteConfs.resolve(s.domain() + ".conf")).append('\n');
        return sb.toString();
    }

    /** The sites there are, each with its own user (one without is not isolated: nothing of its to rotate as its own). */
    static List<Site> sites() {
        List<Site> out = new ArrayList<>();
        for (String d : VirtualHost.inventory()) {
            if (!VirtualHost.acceptableName(d)) continue;
            Optional<SiteUser.User> u = SiteUser.siteUserOf(d);
            if (u.isPresent() && u.get().name().matches("[a-z0-9_]{1,32}")) out.add(new Site(d, u.get().name()));
        }
        return out;
    }

    /** The files as the sites are now: true when one was written or removed, false when they all already were. */
    public static synchronized boolean ensure() throws IOException {
        List<Site> sites = sites();
        Path root = VirtualHost.sitesRoot();
        boolean changed = Redrawn.tend(rotation(root, sites));
        if (!Files.isDirectory(siteConfs, LinkOption.NOFOLLOW_LINKS)) {
            Files.deleteIfExists(siteConfs);
            Files.createDirectories(siteConfs);
            changed = true;
        }
        // Read by each site's user: root's, rwxr-xr-x (the panel's umask is 077).
        Files.setPosixFilePermissions(siteConfs, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
        java.util.Set<String> wanted = new java.util.TreeSet<>();
        for (Site s : sites) {
            wanted.add(s.domain() + ".conf");
            changed |= Redrawn.tend(own(root, s));
        }
        // A site that is gone: its file too (only the panel's names: a site's name and ".conf").
        try (java.util.stream.Stream<Path> in = Files.list(siteConfs)) {
            for (Path p : in.toList()) {
                String n = p.getFileName().toString();
                if (wanted.contains(n) || !n.endsWith(".conf") || !VirtualHost.acceptableName(n.substring(0, n.length() - 5))) continue;
                Files.deleteIfExists(p);
                Redrawn.forget("site-rotation:" + n.substring(0, n.length() - 5));
                changed = true;
            }
        }
        if (!Files.isDirectory(cronFile.getParent(), LinkOption.NOFOLLOW_LINKS)) Files.createDirectories(cronFile.getParent());
        changed |= Redrawn.tend(nightly(sites));
        return changed;
    }

    /** newsyslog's file with nginx's logs of every site: a site more is two lines more. */
    private static Redrawn.File rotation(Path root, List<Site> sites) { return new Redrawn.File("site-logs", conf, () -> text(root, sites), Redrawn.plain(conf)); }

    /** The rotation of the logs a site writes itself. */
    private static Redrawn.File own(Path root, Site s) {
        Path f = siteConfs.resolve(s.domain() + ".conf");
        return new Redrawn.File("site-rotation:" + s.domain(), f, () -> siteText(root, s), Redrawn.plain(f));
    }

    /** cron's file that rotates them, a line for each site. */
    private static Redrawn.File nightly(List<Site> sites) { return new Redrawn.File("site-logs-cron", cronFile, () -> cronText(sites), Redrawn.plain(cronFile)); }

    static List<HandEdits.Place> places() throws IOException {
        List<Site> sites = sites();
        Path root = VirtualHost.sitesRoot();
        List<HandEdits.Place> out = new java.util.ArrayList<>(List.of(Redrawn.place(rotation(root, sites)), Redrawn.place(nightly(sites))));
        for (Site s : sites) out.add(Redrawn.place(own(root, s)));
        return out;
    }

    /** At every start, and after a site is made or deleted: never an error of its own, only said. */
    public static void ensureQuietly() {
        try {
            if (ensure()) LOGGER.info("[SiteLogs] DONE: " + conf + " written: the logs of " + sites().size() + " sites rotated every night, " + KEEP + " kept");
        } catch (Throwable t) {
            LOGGER.log(org.daemoxcp.web.util.LinkTarget.level(t), "[SiteLogs] " + conf + " not written: " + t.getMessage());
        }
    }
}
