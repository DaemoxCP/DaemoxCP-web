package org.daemoxcp.web.system;

import org.daemoxcp.web.util.FileText;

import java.io.IOException;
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
 *
 * <p>A list whoever manages the server had already is theirs (28/12/2026, until then it was replaced without a word): only
 * root and the sites' users are added to it, on lines of their own, and nobody is taken out. The names in /var/cron/deny,
 * which crontab(1) no longer reads once there is a list, are not put among the people.
 */
public final class CronAllow {

    private static final Logger LOGGER = Logger.getLogger(CronAllow.class.getName());

    private CronAllow() {}

    static Path allow = Path.of("/var/cron/allow");
    static Path deny = Path.of("/var/cron/deny");
    static Path tabs = Path.of("/var/cron/tabs");
    static Path passwd = Path.of("/etc/passwd");

    static final String MARK = "# Written by DaemoxCP Web: who may use crontab (root, the sites' users, the people).";
    /** How a list of the panel's begins, whatever its words. */
    private static final String OURS = "# Written by DaemoxCP Web";
    static final String ADDED = "# Added by DaemoxCP Web: root and the sites' users.";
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
        return allowed(passwdLines, inJail, u -> true);
    }

    /** The same, with only the people that {@code people} says. */
    static List<String> allowed(List<String> passwdLines, java.util.function.Predicate<String> inJail, java.util.function.Predicate<String> people) {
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
            boolean person = person(f[0], uid, f[5], f[6]) && people.test(f[0]);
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

    /** A list that is not the panel's, with who must be in it added at the end; null when they are all there. Pure. */
    static List<String> withNeeded(List<String> theirs, java.util.Collection<String> needed) {
        List<String> add = needed.stream().filter(n -> theirs.stream().noneMatch(l -> l.strip().equals(n))).toList();
        if (add.isEmpty()) return null;
        List<String> out = new ArrayList<>(theirs);
        if (!out.contains(ADDED)) out.add(ADDED);
        out.addAll(add);
        return out;
    }

    private static String withAll(String text, List<String> needed) {
        List<String> next = text == null ? null : withNeeded(text.lines().toList(), needed);
        return next == null ? text : String.join("\n", next) + "\n";
    }

    /** The names a list of somebody's lacks, added to it. */
    private static void write(List<String> needed) {
        try {
            String now = FileText.read(allow), next = withAll(now, needed);
            if (next.equals(now)) return;
            AtomicReplace.textKeepingRights(allow, next, "rw-------");
        } catch (IOException e) {
            LOGGER.log(org.daemoxcp.web.util.LinkTarget.level(e), "[CronAllow] " + allow + " not written: " + e.getMessage());
        }
    }

    /** The panel's own list, drawn again as the sites and the people of the server change. */
    private static Redrawn.File file(List<String> wanted) {
        return new Redrawn.File("cron-allow", allow, () -> String.join("\n", wanted) + "\n", text -> {
            if (text == null) return Files.deleteIfExists(allow);
            AtomicReplace.textKeepingRights(allow, text, "rw-------");
            return true;
        });
    }

    /** For the page; null where there is no cron. */
    static HandEdits.Place place() throws IOException {
        if (!Files.isDirectory(allow.getParent(), LinkOption.NOFOLLOW_LINKS)) return null;
        String now = HandEdits.text(allow);
        boolean theirs = now != null && !now.isBlank() && !now.startsWith(OURS);
        Set<String> denied = Files.isRegularFile(deny) ? Set.copyOf(FileText.lines(deny)) : Set.of();
        List<String> lines = allowed(FileText.lines(passwd), u -> JailCron.jailOf(u) != null, u -> !theirs && !denied.contains(u));
        List<String> needed = lines.subList(1, lines.size());
        return theirs ? HandEdits.Place.change("cron-allow", allow, text -> withAll(text, needed), () -> write(needed)) : Redrawn.place(file(lines));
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
            String now = Files.isRegularFile(allow) ? FileText.read(allow) : null;
            boolean theirs = now != null && !now.isBlank() && !now.startsWith(OURS);
            Set<String> denied = Files.isRegularFile(deny) ? Set.copyOf(FileText.lines(deny)) : Set.of();
            List<String> lines = allowed(FileText.lines(passwd), u -> JailCron.jailOf(u) != null, u -> !theirs && !denied.contains(u));
            if (!also.isEmpty()) {
                TreeSet<String> names = new TreeSet<>(lines.subList(1, lines.size()));
                for (String a : also) if (a.matches("[a-z_][a-z0-9_-]{0,31}")) names.add(a);
                lines = new ArrayList<>(List.of(MARK));
                lines.addAll(names);
            }
            if (theirs) {
                List<String> needed = lines.subList(1, lines.size());
                Redrawn.keep("cron-allow", now);    // if this list goes, the panel does not put one of its own there
                boolean changed = HandEdits.tend(HandEdits.Place.change("cron-allow", allow, text -> withAll(text, needed), () -> write(needed)));
                if (changed) LOGGER.info("[CronAllow] DONE: " + allow + " is not the panel's: root and the sites' users added, everything else as it was");
                return;
            }
            List<String> wanted = lines;
            if (Redrawn.tend(file(wanted)))
                LOGGER.info("[CronAllow] DONE: " + allow + ": " + String.join(", ", wanted.subList(1, wanted.size())) + " may use crontab");
            // Taken away by hand: every user of the server may have a crontab, as FreeBSD does by itself.
            if (!Files.isRegularFile(allow)) return;
            lines = FileText.lines(allow);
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
                LOGGER.info("[CronAllow] crontabs of users that may no longer use crontab, still run by cron: " + String.join(", ", others)
                        + " (see them on the Cron page)");
        } catch (IOException e) {
            LOGGER.warning("[CronAllow] not applied: " + e.getMessage());
        }
    }
}
