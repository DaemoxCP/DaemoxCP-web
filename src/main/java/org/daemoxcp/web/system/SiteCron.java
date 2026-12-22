package org.daemoxcp.web.system;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Which site a cron job belongs to, and whether it can run with only that site's privileges.
 *
 * It serves a single rule: a site's cron lives in its user's crontab, not in
 * root's. Without it, the isolation of SiteUser lasts as long as a web request and ends at the first
 * scheduled job: the site's PHP runs as esempio_it, but its cron as root, and a
 * compromised site that manages to touch its own code gets root a minute later.
 *
 * Recognition is BY PATH: the command mentions /home/panel/&lt;site&gt;/ and &lt;site&gt; is one of the
 * virtual hosts that really exist. It is a heuristic, not a guarantee, and that must be said: it catches the
 * normal case (php /home/panel/esempio.it/public_html/cron.php) and does not catch a wrapper
 * script outside the site nor a command that enters the site with relative paths. What it does
 * not recognize stays where it is: this class moves nothing by itself, it only says where a
 * job should be.
 *
 * Two different things stop or accompany a move:
 *  - a BLOCKER stops it, because moving the job would make it fail: a command that
 *    needs root, or a site that is not isolated yet and so has no user to live under; or because
 *    moving it would be unsafe: a job found in a crontab that is not root's nor a person's (F8);
 *  - a WARNING does not stop it: the job is moved and it is said what needs fixing. It applies to a
 *    job that writes into logs/ a file that is not its own. The rule is that no job of a
 *    site stays under root, so it is moved anyway and flagged.
 *
 * The list of privileged commands is not a validation blacklist (r4): it does not filter an
 * input, it classifies a command that the administrator wrote themselves. And it is on the
 * cautious side: a false positive LEAVES the job where it is and says so, it does not force the move.
 */
public final class SiteCron {

    private SiteCron() {}

    /** The reason for a blocker or a warning. The detail is the piece that causes it. */
    public record Note(String code, String detail) {}

    /** A command that needs root: moving it under the site's user would make it fail. */
    public static final String PRIVILEGE = "privilege";
    /** A file inside logs/ that the site cannot create: it is moved, but the redirection must be changed. */
    public static final String UNWRITABLE_LOG = "unwritableLog";
    /** The site is not isolated: there is no user to move the job to. */
    public static final String NOT_ISOLATED = "notIsolated";
    /**
     * The job is in a crontab that is neither root's nor a person's of the server (another site's user, a service, the
     * panel's own): whoever runs as that user may have written it, and moving it would run it as the site it names.
     */
    public static final String UNTRUSTED_SOURCE = "untrustedSource";

    /**
     * Where a job is and where it should be.
     *
     * @param site      the site the command touches, or null if it touches none
     * @param siteUser  that site's user, or null if the site is not isolated
     * @param misplaced the job belongs to a site and is in a crontab that is not its own. True also
     *                  when there is a blocker: the risk is there anyway, it is only the
     *                  automatic move that cannot be done
     * @param blocker   what prevents the move, or null
     * @param warning   what needs fixing in the job, without this preventing the move
     */
    public record Verdict(String site, String siteUser, boolean misplaced, Note blocker, Note warning) {
        /** A job to move, and one that can be moved without it failing. */
        public boolean movable() { return misplaced && blocker == null; }
    }

    private static final Verdict NONE = new Verdict(null, null, false, null, null);

    /**
     * Commands that need root on FreeBSD. It is not a validation blacklist (r4): it does not
     * decide whether an input is acceptable, it classifies a command written by the administrator.
     */
    private static final List<String> PRIVILEGED = List.of(
            "service", "sysrc", "pkg", "pw", "chown", "mount", "umount", "sysctl",
            "kldload", "kldunload", "zfs", "zpool", "pfctl", "newsyslog", "shutdown",
            "reboot", "halt", "freebsd-update", "certbot", "acme.sh", "crontab",
            "su", "sudo", "doas");

    /** The two files in logs/ that belong to the site: it cannot create the others in there. */
    private static final List<String> SITE_LOGS = List.of("php_errors.log", SiteUser.LOG_CRON);

    // Variables only so that the tests do not need the real sites on disk.
    static Path sites = Path.of(VirtualHost.SITES_ROOT);
    static Supplier<List<String>> list = VirtualHost::inventory;
    static Function<String, Optional<String>> userOf =
            d -> SiteUser.siteUserOf(d).map(SiteUser.User::name);
    /** Whether a crontab may give a job to a site's crontab: root's or a person's (rootOrPerson); tests replace it. */
    static java.util.function.Predicate<String> trustedSource = SiteCron::rootOrPerson;

    /**
     * Root's (any account with uid 0) or a person's of the server (CronAllow.person: from uid 1000, a real shell, not a
     * site's, not the panel's). Only those crontabs are written by someone the panel may trust to name a site: a site's
     * user's crontab is that site's PHP's to write, and a jail's root's to write too when the site's PHP runs in one
     * (security review of 01/12/2026, F8: a line naming site B in site A's crontab, moved by "Move all", ran as B).
     */
    static boolean rootOrPerson(String owner) {
        List<SiteUser.User> all = SiteUser.allUsers();
        if (all == null) return false;
        for (SiteUser.User u : all)
            if (u.name().equals(owner)) return u.uid() == 0 || CronAllow.person(u.name(), u.uid(), u.homeDir(), u.shell());
        return false;
    }

    /**
     * What judge reads of the system, read once for a whole page or a whole "Move all" (security review of 01/12/2026,
     * F69: the sites' list and /etc/passwd were read again for every job of every crontab, holding the Cron page's lock).
     */
    public static final class Known {
        final List<String> sites;
        private final java.util.Map<String, Optional<String>> users = new java.util.HashMap<>();
        private final java.util.Map<String, Boolean> trusted = new java.util.HashMap<>();

        Known(List<String> sites) { this.sites = sites; }

        Optional<String> userOf(String site) { return users.computeIfAbsent(site, userOf); }

        boolean trusted(String owner) { return trusted.computeIfAbsent(owner, trustedSource::test); }
    }

    /** The system as it is now, for a series of judge calls. */
    public static Known known() {
        return new Known(list.get());
    }

    /**
     * The site the command touches, or null. The first path /home/panel/&lt;name&gt;/ whose
     * &lt;name&gt; is a virtual host that exists: this way the panel's jar, which is in the same
     * folder, is not taken for a site.
     */
    public static String siteOf(String command) {
        return siteOf(command, list.get());
    }

    /** As siteOf(command), among these sites. */
    static String siteOf(String command, List<String> known) {
        if (command == null || command.isEmpty()) return null;
        if (known.isEmpty()) return null;
        String base = sites.toString();
        int k = 0;
        while ((k = command.indexOf(base, k)) >= 0) {
            int after = k + base.length();
            // The character after it must be "/", otherwise /home/panelloX would pass for /home/panel.
            if (after < command.length() && command.charAt(after) == '/') {
                int end = nameEnd(command, after + 1);
                String name = command.substring(after + 1, end);
                if (!name.isEmpty() && known.contains(name)) return name;
            }
            k = after;
        }
        return null;
    }

    /** The command that needs root, or null. The bare name, so that /usr/sbin/service counts as service. */
    public static String privilegedCommand(String command) {
        if (command == null) return null;
        for (String piece : command.split("[\\s;|&()<>]+")) {
            if (piece.isEmpty()) continue;
            // The rc.d scripts are privileged whatever name they have.
            if (piece.contains("/etc/rc.d/")) return piece;
            String bare = piece.substring(piece.lastIndexOf('/') + 1);
            if (PRIVILEGED.contains(bare)) return bare;
        }
        return null;
    }

    /**
     * A file inside the site's logs/ that the site cannot write, or null. In logs/, which belongs to
     * root so that the site does not rewrite its own history, the site owns only php_errors.log
     * and cron.log: a job that writes elsewhere in there works as root and fails once moved,
     * because it cannot create a new file in the folder. It does not stop the move: it is
     * accompanied by a warning that says which file, and where to point instead.
     */
    public static String unwritableLog(String command, String site) {
        if (command == null || site == null) return null;
        String base = sites.resolve(site).resolve("logs").toString();
        int k = 0;
        while ((k = command.indexOf(base, k)) >= 0) {
            int after = k + base.length();
            if (after < command.length() && command.charAt(after) == '/') {
                int end = nameEnd(command, after + 1);
                String file = command.substring(after + 1, end);
                if (!file.isEmpty() && !SITE_LOGS.contains(file)) return file;
            }
            k = after;
        }
        return null;
    }

    /** The verdict on a job that is in crontabOwner's crontab. */
    public static Verdict judge(String crontabOwner, String command) {
        return judge(crontabOwner, command, known());
    }

    /** The verdict on a job that is in crontabOwner's crontab, with the system read once (known()). */
    public static Verdict judge(String crontabOwner, String command, Known k) {
        String site = siteOf(command, k.sites);
        if (site == null) return NONE;
        String user = k.userOf(site).orElse(null);
        // Site not isolated: its user does not exist yet, so there is nowhere to move the job.
        // First the site is isolated (Virtual Host page), then the job has a home.
        if (user == null) return new Verdict(site, null, true, new Note(NOT_ISOLATED, site), null);
        String log = unwritableLog(command, site);
        Note warning = log == null ? null : new Note(UNWRITABLE_LOG, log);
        // Already in the right crontab: nothing to move, but the warning applies anyway, because that
        // job cannot write even where it is now.
        if (user.equals(crontabOwner)) return new Verdict(site, user, false, null, warning);
        // Out of a crontab whoever runs as its user may have written, never into a site's (F8): it stays, said.
        if (!k.trusted(crontabOwner)) return new Verdict(site, user, true, new Note(UNTRUSTED_SOURCE, crontabOwner), warning);
        String privileged = privilegedCommand(command);
        if (privileged != null) return new Verdict(site, user, true, new Note(PRIVILEGE, privileged), warning);
        return new Verdict(site, user, true, null, warning);
    }

    /** Where a file or folder name ends inside a shell command. */
    private static int nameEnd(String s, int from) {
        int k = from;
        while (k < s.length()) {
            char c = s.charAt(k);
            if (c == '/' || c == ' ' || c == '\t' || c == ';' || c == '|' || c == '&'
                    || c == '>' || c == '<' || c == '"' || c == '\'' || c == ')' || c == '(') break;
            k++;
        }
        return k;
    }
}
