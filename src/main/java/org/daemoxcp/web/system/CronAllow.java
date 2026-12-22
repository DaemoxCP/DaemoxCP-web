package org.daemoxcp.web.system;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.logging.Logger;

/**
 * Who may use crontab(1): root, the sites' users and the people of the server, not the service users (28/11/2026,
 * security review, group C, the owner's decision).
 *
 * <p>Without /var/cron/allow and /var/cron/deny every user may install a crontab of its own (crontab(1): "If neither of
 * these files exists ... all users will be able to use this command"). So whoever takes over www, mysql, kafka or the
 * panel's own web part user could leave jobs that run on and on. With the file, "you must be listed therein in order to
 * be allowed to use this command". Listed: root and every other account with uid 0, such as FreeBSD's toor (the panel
 * installs every crontab with crontab -u, as root; crontab(1) checks the user named by -u, so without toor in the file
 * root could not run "crontab -u toor", and only root can act as toor anyway), the users
 * the panel made for the sites (the Cron page puts a site's jobs in its own crontab), and the people: users from uid
 * 1000 with a shell that is not nologin. cron(8) still runs a crontab already installed; such a crontab of a service
 * user is said in the log. Written at every start and when a site gets its user.
 */
public final class CronAllow {

    private static final Logger LOGGER = Logger.getLogger(CronAllow.class.getName());

    private CronAllow() {}

    static Path allow = Path.of("/var/cron/allow");
    static Path tabs = Path.of("/var/cron/tabs");
    static Path passwd = Path.of("/etc/passwd");

    static final String MARK = "# Written by DaemoxCP Web: who may use crontab (root, the sites' users, the people). Rewritten at its start.";
    private static final Set<String> NO_SHELL = Set.of("/usr/sbin/nologin", "/sbin/nologin", "/nonexistent", "/usr/bin/false", "/bin/false", "");

    /** The users allowed, from /etc/passwd's lines; a site's user whose site's PHP runs in a jail is not (JailCron). */
    static List<String> allowed(List<String> passwdLines) {
        return allowed(passwdLines, u -> JailCron.jailOf(u) != null);
    }

    /**
     * The users allowed, from /etc/passwd's lines, but not a site's user that {@code inJail} says has its cron in a jail
     * (PHP-JAILS.md stage 5: its crontab is the jail's, and the jail's own allow file lists it). Pure but for inJail.
     */
    static List<String> allowed(List<String> passwdLines, java.util.function.Predicate<String> inJail) {
        Set<String> out = new TreeSet<>();
        out.add("root");
        for (String l : passwdLines) {
            if (l.isBlank() || l.startsWith("#")) continue;
            String[] f = l.split(":", -1);
            if (f.length < 7 || !f[0].matches("[a-z_][a-z0-9_-]{0,31}")) continue;
            int uid;
            try { uid = Integer.parseInt(f[2]); } catch (NumberFormatException e) { continue; }
            boolean superUser = uid == 0;
            boolean site = SiteUser.siteOf(f[0], f[4], f[5]) != null;
            boolean person = person(f[0], uid, f[5], f[6]);
            if (site && inJail.test(f[0])) continue;
            if (superUser || site || person) out.add(f[0]);
        }
        List<String> list = new ArrayList<>();
        list.add(MARK);
        list.addAll(out);
        return list;
    }

    /**
     * A person of the server: from uid 1000, a shell that is not nologin, not one of the panel's own users and not an
     * account the panel made for a site (its home under /home/panel, a field only root may change). Until 01/12/2026 a
     * site's user was taken for one by its comment, which the account itself may change (F61); and the work part's user
     * was not left out. Pure.
     */
    static boolean person(String name, int uid, String homeDir, String shell) {
        return uid >= 1000 && uid < 65534 && shell != null && !NO_SHELL.contains(shell.strip())
                && !name.equals(PanelSeparation.USER) && !name.equals(WorkPart.USER) && !SiteUser.homeInSites(homeDir);
    }

    /** At every start (RootPartStart.bootRepairs) and when a site gets its user, as root. */
    public static void ensure() {
        ensure(Set.of());
    }

    /**
     * As ensure(), with {@code also} allowed besides: a site's user while its crontab moves between the server and a
     * jail (SitePhp.place), which crontab(1) must accept on both sides (measured on the VM, 01/12/2026: the crontab of a
     * site going back to the server's PHP was refused, "you are not allowed to use this program").
     */
    public static void ensure(Set<String> also) {
        try {
            if (!Files.isDirectory(allow.getParent(), LinkOption.NOFOLLOW_LINKS)) return;
            List<String> lines = allowed(Files.readAllLines(passwd, StandardCharsets.UTF_8));
            if (!also.isEmpty()) {
                TreeSet<String> names = new TreeSet<>(lines.subList(1, lines.size()));
                for (String a : also) if (a.matches("[a-z_][a-z0-9_-]{0,31}")) names.add(a);
                lines = new ArrayList<>(List.of(MARK));
                lines.addAll(names);
            }
            if (Files.isSymbolicLink(allow)) Files.delete(allow);
            String now = Files.isRegularFile(allow, LinkOption.NOFOLLOW_LINKS) ? Files.readString(allow, StandardCharsets.UTF_8) : null;
            if (!(String.join("\n", lines) + "\n").equals(now)) {
                AtomicReplace.lines(allow, lines, "rw-------");
                LOGGER.info("[CronAllow] DONE: " + allow + ": only " + String.join(", ", lines.subList(1, lines.size())) + " may use crontab");
            }
            List<String> others = new ArrayList<>();
            if (Files.isDirectory(tabs, LinkOption.NOFOLLOW_LINKS)) {
                try (var ds = Files.newDirectoryStream(tabs)) {
                    for (Path t : ds) {
                        String n = t.getFileName().toString();
                        if (!lines.contains(n)) others.add(n);
                    }
                }
            }
            if (!others.isEmpty())
                LOGGER.warning("[CronAllow] crontabs of users that may no longer use crontab, still run by cron: " + String.join(", ", others)
                        + " (see them on the Cron page)");
        } catch (IOException e) {
            LOGGER.warning("[CronAllow] not applied: " + e.getMessage());
        }
    }
}
