package org.daemoxcp.web.system;

import org.json.JSONArray;
import org.json.JSONObject;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.util.FileText;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A system user for each site: it owns the site's files and runs its
 * PHP, so a compromised site can damage only itself.
 *
 * Before, all sites used the same PHP-FPM pool (user www) and the files belonged to root: the PHP
 * of one site could read the files of all the others (wp-config.php included), and the
 * PHP_VALUE settings of one site stayed in the processes shared with the others.
 *
 * For the site "esempio.it", with user "esempio_it":
 *  - the user: shell /usr/sbin/nologin, no password, home in the site's folder, group
 *    with the same name; in the comment field "Panel site esempio.it", which is how the panel
 *    recognizes it as its own (a user with the same name but another comment is not touched);
 *  - /home/panel/esempio.it: root:www 751. Owned by root, so the site cannot rewrite its
 *    own root and the folder is valid as ChrootDirectory for sshd; 751 so that nginx
 *    (www) enters it through the group and the site's PHP passes through via the others bit. The other
 *    sites pass through but do not read: inside, every folder denies on its own. FreeBSD gives new
 *    files the folder's group, so the files created by PHP also stay in group www;
 *  - public_html and errors: owned by the user, group www, u+rwX,g+rX, nothing for others;
 *  - tmp: owned by the user, 700. Uploads, sessions and temporary files of its PHP live there;
 *  - logs: root:esempio_it 751, nginx's logs, the site reads them but does not change them; nginx's workers (www) pass
 *    through the x bit for others to open them again after each night's rotation (28/12/2026: with 750 they could not,
 *    and went on writing in the file just taken away; the logs are www:esempio_it 640); php_errors.log and
 *    cron.log there are links into site_logs (jobs written with the old path keep writing);
 *  - site_logs: the user's, 750, its own two logs (640): PHP's errors and the site's cron's output, rotated every
 *    night by newsyslog run as the site's user (SiteLogs), never by root (SITE-JAIL-BOUNDARY.md stage 2);
 *  - ssl stays root:wheel 0700, the key 0600 (SiteKeys): neither the site's PHP nor nginx's workers read it;
 *  - a PHP-FPM pool all its own: /usr/local/etc/php-fpm.d/esempio_it.conf, socket
 *    /var/run/php-fpm-esempio_it.sock (www:www 660), and in the site's nginx configuration the
 *    fastcgi_pass points there.
 *
 * The order of the steps is chosen so that an error leaves the site as before: first the pool (which
 * on its own serves no request), then the nginx configuration tested with nginx -t, and
 * only when both are in place the file owners and the nginx reload.
 */
public final class SiteUser {

    private static final Logger LOGGER = Logger.getLogger(SiteUser.class.getName());

    private SiteUser() {}

    public static final String COMMENT = "Panel site ";
    /**
     * The file into which a site's cron can write. Inside logs/, which belongs to root so that the
     * site does not rewrite its own history, this one is its own: without it, a site job moved
     * into its crontab would have nowhere to write, because it cannot create files in the folder.
     */
    public static final String LOG_CRON = "cron.log";
    /**
     * The site's own logs, its user's folder (SITE-JAIL-BOUNDARY.md stage 2, security review of 01/12/2026, F16, F46):
     * its PHP's errors and its cron's output. Until then they were in logs/, among nginx's, and the whole folder was
     * mounted read-write in the site's PHP jail, whose root could put links where nginx's master and newsyslog, both
     * root, open and rotate.
     */
    public static final String SITE_LOGS = "site_logs";
    /** The two logs the site writes itself. */
    public static final List<String> SITE_LOG_NAMES = List.of("php_errors.log", LOG_CRON);
    /** What of a site's folder its PHP's jail sees, each mounted on its own: never logs/, ssl/, nor the folder itself. */
    public static final List<String> IN_JAIL = List.of("public_html", "tmp", SITE_LOGS);
    /**
     * The copies of the certificates of the MySQL accounts the site uses (SiteMysqlTls, MYSQL-ACCOUNT-CERTS.md stage 3):
     * root's, the site's group reads them; in the jail too, read-only.
     */
    public static final String MYSQL_TLS = "mysql_tls";
    /** What of a site's folder its PHP's jail sees read-only, each mounted on its own. */
    public static final List<String> IN_JAIL_READ_ONLY = List.of(MYSQL_TLS);
    /** Every folder of a site its PHP's jail sees, in the order they are mounted: the read-only ones last. */
    public static final List<String> IN_JAIL_ALL = java.util.stream.Stream.concat(IN_JAIL.stream(), IN_JAIL_READ_ONLY.stream()).toList();
    /** logs/php_errors.log and logs/cron.log: links into site_logs/, the text of each. */
    public static final Map<String, String> LOG_LINKS = Map.of("php_errors.log", "../" + SITE_LOGS + "/php_errors.log",
            LOG_CRON, "../" + SITE_LOGS + "/" + LOG_CRON);
    /** A log of before found as a file where its link goes: kept with this added to its name. */
    static final String BEFORE_SITE_LOGS = ".before-site-logs";
    /** The folders a site's folder holds; anything else in it is the administrator's, left alone (by the guard too). */
    public static final List<String> SITE_FOLDERS = List.of("public_html", "tmp", SITE_LOGS, "logs", "ssl", "errors", "filemanager_backups", MYSQL_TLS);
    public static final String SHARED_SOCKET = "/var/run/php-fpm.sock";

    // Variables only so that the tests work in a temporary folder with a fake system.
    static Path sites = Path.of(VirtualHost.SITES_ROOT);
    static Path vhosts = Path.of(VirtualHost.VHOSTS);
    static Path pool = Path.of("/usr/local/etc/php-fpm.d");
    static Path passwd = Path.of("/etc/passwd");
    static String socketFolder = "/var/run";
    static OsAccess os = new RealOs();

    /** The system commands needed: one per line, never a shell. */
    interface OsAccess {
        Outcome run(String... command);
        /** The socket exists and is a socket. */
        boolean socketReady(String path);
        /** The owner of a file, without following links. */
        Optional<String> owner(Path p);
        /**
         * Owner and mode given by root inside a site's folder, never through a link (SafeTree): {@code what} is
         * "tree" (the folder and everything in it), "entry" (that one entry), "folder" or "file" (made if missing),
         * "guard" (links and special files removed from a folder only root writes: in the site's folder those with
         * the name of one of its folders, in logs/ all but the two log links; in site_logs/ those with a log's name; SafeTree.guard), "link" (the link made, {@code owner} being its text: SafeTree.link);
         * {@code names} are below the sites' folder.
         */
        SafeTree.Result files(String what, List<String> names, String owner, String mode);
    }

    public record Outcome(boolean ok, String output) {}

    /** A line of /etc/passwd, without the password (which is not there). */
    public record User(String name, int uid, int gid, String comment, String homeDir, String shell) {}

    // ===================== names =====================

    /** A site's user as the panel creates it (SafeNames.siteUser). */
    static boolean validUserName(String n) {
        return org.daemoxcp.web.security.SafeNames.siteUser(n);
    }

    /**
     * The user name for a domain: lowercase, dots and hyphens become "_", at most
     * 24 characters (FreeBSD accepts 32, but ps and top show fewer), and if there is already a
     * user with that name, a number at the end. It always starts with a letter.
     */
    public static String nameForDomain(String domain, Predicate<String> taken) {
        String base = domain.toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9]", "_").replaceAll("_+", "_")
                .replaceAll("^_|_$", "");
        if (base.isEmpty() || !Character.isLetter(base.charAt(0))) base = "s_" + base;
        if (base.length() > 24) base = base.substring(0, 24).replaceAll("_$", "");
        if (!taken.test(base)) return base;
        for (int i = 2; i < 1000; i++) {
            String suffix = "_" + i;
            String n = (base.length() + suffix.length() > 24 ? base.substring(0, 24 - suffix.length()) : base) + suffix;
            if (!taken.test(n)) return n;
        }
        throw new IllegalStateException("no free user name for " + domain);
    }

    public static String socketOf(String user) {
        return socketFolder + "/php-fpm-" + user + ".sock";
    }

    // ===================== /etc/passwd =====================

    static List<User> readPasswd(String text) {
        List<User> r = new ArrayList<>();
        for (String line : text.split("\n")) {
            if (line.isBlank() || line.startsWith("#")) continue;
            String[] c = line.split(":", -1);
            if (c.length < 7) continue;
            try {
                r.add(new User(c[0], Integer.parseInt(c[2]), Integer.parseInt(c[3]), c[4], c[5], c[6]));
            } catch (NumberFormatException ignored) { /* broken line: it is not a user */ }
        }
        return r;
    }

    /**
     * Every user of /etc/passwd, for whoever needs their uids (PfPolicy, SiteLimits, SiteCron); null when it could not
     * be read. Until 18/12/2026 that was no user: rctl.conf written without the sites' limits, the kernel's rules taken
     * away, pf's rules for the sites' users dropped.
     */
    public static List<User> allUsers() {
        try {
            return readPasswd(FileText.read(passwd));
        } catch (IOException e) {
            LOGGER.warning("Cannot read " + passwd + ": " + e.getMessage());
            return null;
        }
    }

    /**
     * What follows a new site user: it may use crontab (CronAllow), pf keeps it from the panel's and Kafka's ports and
     * from port 25 (PfPolicy), and it gets its limits (SiteLimits). A test puts its own here: they touch the system's
     * files.
     */
    static Runnable afterNewUser = () -> {
        CronAllow.ensure();
        org.daemoxcp.web.security.PfPolicy.ensure();
        SiteLimits.ensure();
    };

    /** What follows a site user removed: the same lists written again, without it (a test's afterNewUser too). */
    static Runnable afterUserLeft = () -> afterNewUser.run();

    static List<User> users() {
        try {
            return readPasswd(FileText.read(passwd));
        } catch (IOException e) {
            LOGGER.warning("Cannot read " + passwd + ": " + e.getMessage());
            return List.of();
        }
    }

    static Optional<User> user(String name) {
        return users().stream().filter(u -> u.name().equals(name)).findFirst();
    }

    /**
     * The site an account belongs to, or null. Three things, all of them: a name the panel gives (SafeNames.siteUser, and
     * never the panel's own users), the comment "Panel site <domain>", and the home directory {@code /home/panel/<domain>}
     * the panel gave it with pw. The comment alone is not enough (security review of 01/12/2026, F25, F61): it is the
     * account's full name, which chpass(1) lets every user change for itself, so a site's PHP could take another site's
     * name and be given that site's files at its next isolation. The home directory is a field only root may change
     * (chpass's "home directory" is root-only), so it is the panel's own record of whose account it is. Pure.
     */
    public static String siteOf(String name, String comment, String homeDir) {
        if (name == null || comment == null || homeDir == null || !validUserName(name)) return null;
        if (name.equals(PanelSeparation.USER) || name.equals(WorkPart.USER)) return null;
        if (!comment.startsWith(COMMENT)) return null;
        String domain = comment.substring(COMMENT.length());
        if (domain.isEmpty() || !VirtualHost.acceptableName(domain)) return null;
        return homeDir.equals(sites.resolve(domain).toString()) ? domain : null;
    }

    /**
     * The panel's user for this site: the account siteOf gives to it. The name goes into the pool's path, chown and
     * chroot as root: a user with another name, a home elsewhere, even with the comment (written by hand, or by the
     * account itself), is not the site's (stage 3 of the privilege separation; F25).
     */
    public static Optional<User> siteUserOf(String domain) {
        if (domain == null) return Optional.empty();
        return users().stream().filter(u -> domain.equals(siteOf(u.name(), u.comment(), u.homeDir()))).findFirst();
    }

    /** The users of the sites: user name -> site, by siteOf. To say, next to a user, which site it belongs to. */
    public static Map<String, String> sitesByUser() {
        return sitesByUser(users());
    }

    /** The same, from users already read (allUsers): one reading of /etc/passwd for both. */
    public static Map<String, String> sitesByUser(List<User> all) {
        Map<String, String> r = new java.util.TreeMap<>();
        for (User u : all) {
            String d = siteOf(u.name(), u.comment(), u.homeDir());
            if (d != null) r.put(u.name(), d);
        }
        return r;
    }

    /** True for an account whose home is under the sites' folder: the panel's, never a person of the server. Pure. */
    public static boolean homeInSites(String homeDir) {
        return homeDir != null && (homeDir.equals(sites.toString()) || homeDir.startsWith(sites + "/"));
    }

    // ===================== pool PHP-FPM =====================

    /** The site's pool: it runs as its user, its own socket, its own temporary folder. */
    static String poolText(String user, String domain) {
        Path homeDir = sites.resolve(domain);
        return "; Written by the panel: the PHP of " + domain + " runs as " + user + ", and only as " + user + ".\n"
             + "; What you change here stays: the site's page moves it with the site.\n"
             + "[" + user + "]\n"
             + "user = " + user + "\n"
             + "group = " + user + "\n"
             + "listen = " + socketOf(user) + "\n"
             + "listen.owner = www\n"
             + "listen.group = www\n"
             + "listen.mode = 0660\n"
             + "\n"
             + "; ondemand: no process while the site has no visitors.\n"
             + "pm = ondemand\n"
             + "pm.max_children = 10\n"
             + "pm.process_idle_timeout = 60s\n"
             + "pm.max_requests = 500\n"
             + "chdir = /\n"
             + POOL_LIMITS
             + "\n"
             + "php_admin_value[upload_tmp_dir] = " + homeDir.resolve("tmp") + "\n"
             + "php_admin_value[sys_temp_dir] = " + homeDir.resolve("tmp") + "\n"
             + "php_admin_value[session.save_path] = " + homeDir.resolve("tmp") + "\n"
             + "php_admin_flag[log_errors] = on\n"
             + "php_admin_value[error_log] = " + homeDir.resolve(SITE_LOGS).resolve("php_errors.log") + "\n"
             + phpLimits(homeDir);
    }

    /** How long a site's request may run, in seconds: the pool's request_terminate_timeout, nginx's fastcgi_read_timeout. */
    static final int REQUEST_SECONDS = 300;

    /**
     * What a site's pool keeps it to (28/11/2026, security review, group C), in the pool and added at every start to
     * the pools the panel wrote before (upgradePools):
     * <ul>
     *   <li>request_terminate_timeout: a request that hangs is ended (php-fpm's default 0 means never), at php.ini's
     *       max_execution_time;</li>
     *   <li>security.limit_extensions = .php: only .php files run as PHP (the default also runs .phar; php.net: "only
     *       limit FPM to .php");</li>
     *   <li>open_basedir: the site's PHP opens files of its own folder only;</li>
     *   <li>session.cookie_secure: every site is HTTPS only, so the session cookie never travels over HTTP.</li>
     * </ul>
     */
    static final String POOL_LIMITS = "request_terminate_timeout = " + REQUEST_SECONDS + "s\n"
            + "; only .php files run as PHP\n"
            + "security.limit_extensions = .php\n";

    /** The PHP settings of the pool's limits, for the site's folder. */
    static String phpLimits(Path homeDir) {
        return "; the site's PHP opens files of its own folder only; its session cookie only over HTTPS\n"
                + "php_admin_value[open_basedir] = " + homeDir + "/\n"
                + "php_admin_flag[session.cookie_secure] = on\n";
    }

    // ===================== nginx =====================

    /**
     * The fastcgi_pass of an nginx configuration. Before, it was anchored at the start of the line,
     * and that was an assumption about its own template: the panel always writes the directive on a line
     * of its own, but a configuration modified by hand with the location block compacted --
     * "location ~ \\.php$ { include fastcgi_params; fastcgi_pass unix:...; }" -- did not
     * match, and then the site appeared "without PHP" and was NOT isolated, silently:
     * it stayed on the shared pool looking as if it were fine.
     *
     * Now it is enough that the directive starts after a statement boundary (start of line, ';', '{'
     * or '}'), which is how nginx really delimits it. The lookbehind does not consume the boundary,
     * so two directives on the same line are both rewritten, and a commented line
     * still does NOT match, because '#' is not a statement boundary.
     */
    private static final Pattern FASTCGI_PASS =
            Pattern.compile("(?m)(?<=^|[;{}])([ \\t]*fastcgi_pass[ \\t]+)unix:([^;\\s]+);");

    /** The socket to which the configuration sends the PHP, or null if there is none. */
    public static String socketInConf(String conf) {
        Matcher m = FASTCGI_PASS.matcher(conf);
        return m.find() ? m.group(2) : null;
    }

    // ===================== state =====================

    /** How each site's PHP runs: its user, if it is isolated, and what is missing if not. */
    public static JSONObject state() {
        JSONArray sites = new JSONArray();
        int isolated = 0;
        for (String d : VirtualHost.inventory()) {
            JSONObject s = stateOf(d);
            if (s.optBoolean("isolated")) isolated++;
            sites.put(s);
        }
        return new JSONObject().put("success", true).put("sites", sites).put("isolated", isolated).put("total", sites.length());
    }

    static JSONObject stateOf(String domain) {
        JSONObject r = new JSONObject().put("site", domain);
        String socket = null;
        try {
            socket = socketInConf(FileText.read(vhosts.resolve(domain + ".conf")));
        } catch (IOException ignored) { /* no readable configuration: not isolated */ }
        Optional<User> u = siteUserOf(domain);
        // Where its PHP runs (PHP-JAILS.md): in a jail its pool and socket are the jail's. Looking only at the host's,
        // every start took a site in a jail for one not isolated and isolated it again (seen by upgrade-panel.sh: the
        // second start was not silent).
        String at = u.isPresent() ? SitePhp.placement(domain) : null;
        boolean inJail = at != null && !at.isEmpty();
        boolean poolExists = u.isPresent() && Files.isRegularFile(poolFile(domain, u.get()));
        boolean socketRight = u.isPresent() && (inJail ? SitePhp.socket(at, u.get().name()) : socketOf(u.get().name())).equals(socket);
        Optional<String> owner = os.owner(sites.resolve(domain));
        // Isolated means a site root owned by ROOT. A site with the old layout, with its own
        // folder, shows as NOT isolated: that is the signal that "Isolate" must be redone, and
        // that is how existing sites are migrated without any migration code.
        boolean rootOwnedByRoot = owner.isPresent() && "root".equals(owner.get());
        r.put("user", u.map(User::name).orElse("")).put("socket", socket == null ? "" : socket)
         .put("owner", owner.orElse("")).put("pool", poolExists).put("isolated", poolExists && socketRight && rootOwnedByRoot)
         .put("php", inJail ? at : "host");
        if (socket == null) r.put("noPhp", true);
        return r;
    }

    // ===================== at every start =====================

    /** The pools' first line, as poolText writes it: only these pools are the panel's to change. */
    static final String POOL_MARK = "; Written by the panel: the PHP of ";

    /**
     * At every start (RootPartStart.bootRepairs), as root, the owner's decision of 28/11/2026: every site is isolated. First the
     * pools the panel wrote before get the limits they lack (upgradePools), then every site that has PHP and is not
     * isolated yet is isolated (isolate: its user, its pool, its owners; nginx -t and php-fpm -t before anything is
     * kept). Until then a site that was never isolated ran its PHP as www, nginx's user, and read every other site.
     */
    public static void ensureAtBoot() {
        try {
            siteLogsAll();
        } catch (Throwable e) {
            LOGGER.warning("[SiteUser] the sites' own logs not checked: " + e.getMessage());
        }
        try {
            upgradePools();
        } catch (Throwable e) {
            LOGGER.warning("[SiteUser] the pools' limits not applied: " + e.getMessage());
        }
        try {
            isolateAll();
        } catch (Throwable e) {
            LOGGER.warning("[SiteUser] the sites not isolated at the start: " + e.getMessage());
        }
        HandEdits.settle(pools());
    }

    /**
     * Every isolated site: what a jail's root could have left where only root writes (guard), and its own logs in
     * site_logs/ with the two links in logs/ (siteLogs). Before the pools are written again with their errors there.
     */
    static void siteLogsAll() {
        List<String> opened = new ArrayList<>();
        for (String d : VirtualHost.inventory()) {
            if (!VirtualHost.acceptableName(d)) continue;
            Optional<User> u = siteUserOf(d);
            if (u.isEmpty() || !isolationDone(d, u.get())) continue;
            List<String> errors = guard(d);
            boolean closed = logsClosed(d);
            errors.addAll(siteLogs(u.get().name(), sites.resolve(d)));
            if (closed && !logsClosed(d)) opened.add(d);
            if (!errors.isEmpty()) LOGGER.warning("[SiteUser] " + d + "'s own logs: " + errors);
        }
        if (opened.isEmpty()) return;
        // nginx's workers may be writing in files taken away on an earlier night: they open the logs again now.
        String not = NginxReload.reopenLogs();
        LOGGER.info("[SiteUser] DONE: nginx writes in the logs of " + String.join(", ", opened) + " again after each night's rotation (logs/ "
                + LOGS_MODE + ")" + (not == null ? "" : "; from its next reload, now " + not));
    }

    /** The mode of a site's logs/: www's workers pass through it, its files (640) tell nobody else anything. */
    static final String LOGS_MODE = "751";

    /** True when nginx's workers cannot enter the site's logs/ (as every site's was until 28/12/2026). */
    private static boolean logsClosed(String domain) {
        try {
            return !Files.getPosixFilePermissions(sites.resolve(domain).resolve("logs"), LinkOption.NOFOLLOW_LINKS)
                    .contains(java.nio.file.attribute.PosixFilePermission.OTHERS_EXECUTE);
        } catch (IOException e) {
            return false;
        }
    }

    /** The site's folder, its logs/ and its ssl/ without links (but logs/' two) nor special files; the errors. */
    static List<String> guard(String domain) {
        List<String> errors = new ArrayList<>();
        files(errors, "guard", List.of(domain), null, null);
        files(errors, "guard", List.of(domain, "logs"), null, null);
        files(errors, "guard", List.of(domain, "ssl"), null, null);
        return errors;
    }

    // ===================== a pool somebody changed =====================

    /** What a pool says, without its comments and whatever the order: the pools of before were completed at their end. Pure. */
    static String said(String pool) {
        return pool == null ? null : pool.lines().map(String::strip).filter(l -> !l.isEmpty() && !l.startsWith(";")).map(l -> l.replaceFirst("\\s*=\\s*", " = ")).sorted()
                .collect(java.util.stream.Collectors.joining("\n"));
    }

    /** The site's pool where its PHP runs, on the server or in its jail; null when there is none. */
    private static String pool(String domain, User u) throws IOException {
        String at = SitePhp.placement(domain);
        if (at == null || at.isEmpty()) return HandEdits.text(poolFile(domain, u));
        Path root = PhpJails.path(at), f = poolFile(domain, u);
        return JailFiles.isFile(root, f) ? JailFiles.read(root, f) : null;
    }

    /** Every site's pool, for the page. */
    static List<HandEdits.Place> pools() {
        return VirtualHost.inventory().stream().filter(d -> siteUserOf(d).isPresent()).map(SiteUser::poolPlace).toList();
    }

    /** For the page and before each writing of the pool: whether somebody changed it. */
    static HandEdits.Place poolPlace(String domain) {
        Optional<User> u = siteUserOf(domain);
        String where = u.isEmpty() ? domain : poolFile(domain, u.get()).toString();
        return HandEdits.Place.elsewhere("pool:" + domain, where, () -> u.isEmpty() ? null : said(pool(domain, u.get())),
                () -> u.isEmpty() || pool(domain, u.get()) == null ? null : said(poolText(u.get().name(), domain)), () -> {
            anew.set(domain);
            try {
                JSONObject done = isolate(domain);
                if (!done.optBoolean("success")) LOGGER.warning("[SiteUser] " + domain + "'s pool not drawn again: " + done.optString("error"));
            } finally {
                anew.remove();
            }
        }).copied(() -> u.isEmpty() ? "" : java.util.Objects.requireNonNullElse(pool(domain, u.get()), "")).since(Redrawn.BEFORE);
    }

    /** The site whose pool the page's button asked to draw again whole. */
    private static final ThreadLocal<String> anew = new ThreadLocal<>();

    /**
     * The pool to write for the site, here or in the jail its PHP moves to: the panel's, or the one there is when somebody changed it.
     * That one may come from a jail, whose root could have written anything in it: where it moves to ({@code to}: a jail's version, "" the
     * server) it runs only as the site's own user, on the site's own socket, and reads in no other file, or it is not taken, and a copy of
     * it is put aside ({@link #poolAside}). Where it is already, it only has to answer where nginx asks.
     */
    static String poolFor(String domain, String user, String to, PhpJails.Log log) {
        String drawn = poolText(user, domain);
        if (domain.equals(anew.get())) return drawn;
        try {
            Optional<User> u = siteUserOf(domain);
            String now = u.isEmpty() ? null : pool(domain, u.get());
            if (now == null || !HandEdits.theirs(poolPlace(domain))) return drawn;
            if (sameSite(now, drawn) || to.equals(SitePhp.placement(domain)) && lines(now, "listen = .*").equals(lines(drawn, "listen = .*"))) return now;
            String copy = HandEdits.putAside(poolPlace(domain));
            poolAside.set(copy);
            log.line(domain + "'s pool was changed by hand, and names another user, another socket or another file: the panel's is written, a copy of the other is in " + copy);
        } catch (IOException e) {
            LOGGER.info("[SiteUser] " + domain + "'s pool of before not read: " + e.getMessage());
        }
        return drawn;
    }

    /** Where the last pool that was not taken went, for the page's answer; taken when it is asked. */
    static final ThreadLocal<String> poolAside = new ThreadLocal<>();

    private static List<String> lines(String pool, String like) { return said(pool).lines().filter(l -> l.matches(like)).toList(); }

    /** One pool, the site's: the same user, group and socket as the panel's, and no other file read in. Pure. */
    static boolean sameSite(String pool, String drawn) {
        java.util.function.Function<String, List<String>> whose = text -> said(text).lines()
                .filter(l -> l.startsWith("[") || l.matches("(user|group|listen(\\..+)?) = .*")).toList();
        return whose.apply(pool).equals(whose.apply(drawn)) && said(pool).lines().noneMatch(l -> l.startsWith("include") || l.startsWith("chroot") || l.startsWith("prefix"));
    }

    /** The limits a pool written by the panel lacks, appended to its only section; the same text if none. Pure. */
    static String withLimits(String text, Path homeDir) {
        StringBuilder add = new StringBuilder();
        if (!Pattern.compile("(?m)^request_terminate_timeout[ \\t]*=").matcher(text).find()) add.append("request_terminate_timeout = " + REQUEST_SECONDS + "s\n");
        if (!Pattern.compile("(?m)^security\\.limit_extensions[ \\t]*=").matcher(text).find())
            add.append("; only .php files run as PHP\nsecurity.limit_extensions = .php\n");
        if (!Pattern.compile("(?m)^php_admin_value\\[open_basedir\\][ \\t]*=").matcher(text).find())
            add.append("; the site's PHP opens files of its own folder only\nphp_admin_value[open_basedir] = ").append(homeDir).append("/\n");
        if (!Pattern.compile("(?m)^php_admin_flag\\[session\\.cookie_secure\\][ \\t]*=").matcher(text).find())
            add.append("; its session cookie only over HTTPS\nphp_admin_flag[session.cookie_secure] = on\n");
        String moved = withSiteLogs(text, homeDir);
        if (add.length() == 0) return moved;
        return moved + (moved.endsWith("\n") ? "" : "\n") + "; Added by the panel at its start (28/11/2026): the site's limits\n" + add;
    }

    /** A pool's error_log moved from logs/ to site_logs/ (stage 2); the same text if it is not there. Pure. */
    static String withSiteLogs(String text, Path homeDir) {
        String before = "php_admin_value[error_log] = " + homeDir.resolve("logs").resolve("php_errors.log");
        String after = "php_admin_value[error_log] = " + homeDir.resolve(SITE_LOGS).resolve("php_errors.log");
        return Pattern.compile("(?m)^" + Pattern.quote(before) + "[ \\t]*$").matcher(text).replaceAll(Matcher.quoteReplacement(after));
    }

    /** The pools the panel wrote: their missing limits added, php-fpm -t, put back if it does not pass, one reload. */
    static void upgradePools() throws IOException {
        if (!Files.isDirectory(pool, LinkOption.NOFOLLOW_LINKS)) return;
        Map<Path, String> before = new LinkedHashMap<>();
        Map<String, String> owners = sitesByUser();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(pool, "*.conf")) {
            for (Path p : ds) {
                if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) continue;
                String user = p.getFileName().toString().replaceAll("\\.conf$", "");
                String domain = owners.get(user);
                if (domain == null || !VirtualHost.acceptableName(domain)) continue;
                String text = FileText.read(p);
                if (!text.startsWith(POOL_MARK)) continue;
                String changed = withLimits(text, sites.resolve(domain));
                if (changed.equals(text)) continue;
                if (HandEdits.theirs(poolPlace(domain))) {
                    HandEdits.tend(poolPlace(domain));   // said once
                    continue;
                }
                before.put(p, text);
                writeAtomically(p, changed);
            }
        }
        if (before.isEmpty()) return;
        Outcome test = os.run("/usr/local/sbin/php-fpm", "-t");
        if (!test.ok()) {
            for (Map.Entry<Path, String> e : before.entrySet()) writeAtomically(e.getKey(), e.getValue());
            LOGGER.warning("[SiteUser] php-fpm -t did not pass with the pools' limits: the " + before.size() + " pools are as they were. "
                    + tail(test.output()));
            return;
        }
        Outcome reload = os.run("/usr/sbin/service", "php_fpm", "reload");
        LOGGER.info("[SiteUser] DONE: " + before.size() + " pools with the site's limits (open_basedir, .php only, secure session"
                + " cookie, request timeout)" + (reload.ok() ? ", PHP-FPM reloaded" : "; PHP-FPM not reloaded now: " + tail(reload.output())));
    }

    /** Every site with PHP that is not isolated, isolated. */
    static void isolateAll() {
        JSONArray all = state().getJSONArray("sites");
        for (int i = 0; i < all.length(); i++) {
            JSONObject s = all.getJSONObject(i);
            if (s.optBoolean("isolated") || s.optBoolean("noPhp")) continue;
            String domain = s.getString("site");
            if (SiteConfig.phpByHand(domain)) {
                LOGGER.info("[SiteUser] " + domain + ": its nginx file was changed by hand and sends PHP elsewhere: left so, not isolated at the start");
                continue;
            }
            JSONObject r = isolate(domain);
            if (r.optBoolean("success")) LOGGER.info("[SiteUser] DONE: " + domain + " isolated at the start, its PHP runs as " + r.optString("user"));
            else LOGGER.warning("[SiteUser] LEFT: " + domain + " not isolated at the start: " + r.optString("error") + " " + r.optJSONArray("steps"));
        }
    }

    // ===================== isolation =====================

    /**
     * Creates (or finds again) the site's user and its PHP-FPM pool, sets owners and permissions,
     * and sends the site's PHP to its socket. It can be repeated: it redoes only what is
     * missing, and puts the permissions back in order. If a step fails before the owners, the
     * site stays exactly as it was.
     */
    public static JSONObject isolate(String domain) {
        return isolate(domain, null);
    }

    /**
     * As {@link #isolate(String)}, with the PHP a new site was asked with (VHOST-OVERHAUL.md stage 5): "host" the
     * server's PHP-FPM, "default" or a version a jail's; null as a site of before is isolated (the server's PHP while it
     * serves sites, the default version's jail once every site has moved).
     */
    public static JSONObject isolate(String domain, String choice) {
        poolAside.remove();
        JSONObject done = isolateNow(domain, choice);
        String copy = poolAside.get();
        poolAside.remove();
        if (copy != null && done.optJSONArray("steps") != null) step(done.getJSONArray("steps"), "poolAside", true, I18n.tr("server.site.poolAside", Map.of("copy", copy)));
        if (done.optBoolean("success")) HandEdits.settle(List.of(poolPlace(domain)));   // the pool as the panel wrote it: changed later, it is somebody's
        return done;
    }

    private static synchronized JSONObject isolateNow(String domain, String choice) {
        JSONArray steps = new JSONArray();
        // The server's PHP only while it serves sites (the choices SitePhp.options offers).
        if (choice != null && (!SitePhp.validChoice(choice) || choice.equals("host") && (SitesToJails.moved() || PhpJails.hostVersion().isEmpty())))
            return failure(steps, I18n.tr("server.sitePhp.badChoice"));
        if (!VirtualHost.acceptableName(domain) || !VirtualHost.exists(domain))
            return failure(steps, I18n.tr("server.site.notFound", Map.of("site", String.valueOf(domain))));
        Path homeDir = sites.resolve(domain);
        // The page says which site, never a path (rule r19); the log has it.
        if (!Files.isDirectory(homeDir, LinkOption.NOFOLLOW_LINKS)) {
            LOGGER.warning("[SiteUser] " + domain + " not isolated: no folder at " + homeDir);
            return failure(steps, I18n.tr("server.site.noFolder", Map.of("site", domain)));
        }
        // Its settings (SiteConfig): the stored ones, or read from its file.
        Path conf = vhosts.resolve(domain + ".conf");
        SiteConfig.Settings settings;
        try {
            settings = SiteConfig.settings(domain);
        } catch (IOException e) {
            // The kind of error on the page, its text and the file in the log (rule r19).
            LOGGER.log(java.util.logging.Level.WARNING, "[SiteUser] " + domain + " not isolated: " + conf + " not read", e);
            return failure(steps, I18n.tr("server.site.cantRead", Map.of("site", domain, "error", e.getClass().getSimpleName())));
        }

        // 1. The user: the site's own if it already exists, otherwise a new one with a free name.
        String name;
        Optional<User> existing = siteUserOf(domain);
        if (existing.isPresent()) {
            name = existing.get().name();
            step(steps, "user", true, I18n.tr("server.site.userExists", Map.of("user", name)));
        } else {
            List<User> all = users();
            name = nameForDomain(domain, n -> all.stream().anyMatch(u -> u.name().equals(n)));
            Outcome e = os.run("/usr/sbin/pw", "useradd", "-n", name, "-c", COMMENT + domain, "-d", homeDir.toString(),
                    "-s", "/usr/sbin/nologin", "-w", "no");
            if (!e.ok() || siteUserOf(domain).isEmpty())
                return failure(steps, I18n.tr("server.site.userFailed", Map.of("user", name, "output", tail(e.output()))));
            // The new user may use crontab, and pf keeps it to what a site may reach (afterNewUser).
            afterNewUser.run();
            step(steps, "user", true, I18n.tr("server.site.userCreated", Map.of("user", name)));
        }
        if (!validUserName(name)) return failure(steps, I18n.tr("server.site.badUser", Map.of("user", name)));
        String socket = socketOf(name);

        // A site whose PHP runs in a jail (PHP-JAILS.md): its pool there, nginx left pointing at it. Writing the host's
        // pool and pointing nginx at the host's socket would move it back without a word.
        String jail = SitePhp.placement(domain);
        if (jail != null && !jail.isEmpty()) {
            Optional<User> u = siteUserOf(domain);
            StringBuilder log = new StringBuilder();
            String why = u.isEmpty() ? "no user" : SitePhp.refresh(domain, u.get(), l -> log.append(l).append('\n'));
            step(steps, "pool", why == null, why == null ? I18n.tr("server.site.poolInJail", Map.of("version", jail))
                    : I18n.tr("server.site.poolInJailFailed", Map.of("version", jail, "why", why)), why == null ? null : why + lastLines(log));
            List<String> errors = systemFiles(name, homeDir);
            step(steps, "files", errors.isEmpty(), errors.isEmpty()
                    ? I18n.tr("server.site.filesDone", Map.of("user", name))
                    : I18n.tr("server.site.filesErrors", Map.of("errors", String.join("; ", errors))), String.join("; ", errors));
            if (why != null) errors.add("pool");
            return new JSONObject().put("success", errors.isEmpty()).put("site", domain).put("user", name)
                    .put("socket", SitePhp.socket(jail, name)).put("steps", steps).putOpt("error", errors.isEmpty() ? null : I18n.tr("server.site.partial"));
        }

        // Once every site runs in a jail (PHP-JAILS.md stage 3) the host's PHP-FPM is off: a new site goes straight to
        // the default version's jail, with its user, folder, pool and nginx as any move (SitePhp.place); so does a new
        // site asked with a jail's version.
        if (choice == null ? SitesToJails.moved() : !choice.equals("host")) {
            String chosen = choice == null ? "default" : choice;
            StringBuilder log = new StringBuilder();
            String why = SitePhp.place(domain, chosen, l -> log.append(l).append('\n'));
            String v = SitePhp.effective(chosen);
            step(steps, "pool", why == null, why == null ? I18n.tr("server.site.poolInJail", Map.of("version", v))
                    : I18n.tr("server.site.poolInJailFailed", Map.of("version", v, "why", why)), why == null ? null : why + lastLines(log));
            List<String> errors = systemFiles(name, homeDir);
            step(steps, "files", errors.isEmpty(), errors.isEmpty()
                    ? I18n.tr("server.site.filesDone", Map.of("user", name))
                    : I18n.tr("server.site.filesErrors", Map.of("errors", String.join("; ", errors))), String.join("; ", errors));
            if (why != null) errors.add("pool");
            return new JSONObject().put("success", errors.isEmpty()).put("site", domain).put("user", name)
                    .put("socket", SitePhp.socket(v, name)).put("steps", steps).putOpt("error", errors.isEmpty() ? null : I18n.tr("server.site.partial"));
        }

        // 2. The pool: written, tested with php-fpm -t, loaded. The socket must appear.
        Path filePool = pool.resolve(name + ".conf");
        String poolBefore = null;
        try {
            if (Files.exists(filePool)) poolBefore = FileText.read(filePool);
            writeAtomically(filePool, poolFor(domain, name, "", l -> LOGGER.info("[SiteUser] " + l)));
        } catch (IOException e) {
            // The kind of error on the page, its text (a path) in the log (rule r19).
            LOGGER.log(org.daemoxcp.web.util.LinkTarget.level(e), "[SiteUser] " + domain + "'s pool " + filePool + " not written: " + e.getMessage());
            return failure(steps, I18n.tr("server.site.poolWrite", Map.of("site", domain, "error", e.getClass().getSimpleName())));
        }
        Outcome t = os.run("/usr/local/sbin/php-fpm", "-t");
        if (!t.ok()) {
            restorePool(filePool, poolBefore);
            return failure(steps, I18n.tr("server.site.poolInvalid", Map.of("output", tail(t.output()))));
        }
        Outcome rp = os.run("/usr/sbin/service", "php_fpm", "reload");
        boolean ready = rp.ok() && waitForSocket(socket);
        if (!ready) {
            restorePool(filePool, poolBefore);
            os.run("/usr/sbin/service", "php_fpm", "reload");
            return failure(steps, I18n.tr("server.site.poolNoSocket", Map.of("socket", socket, "output", tail(rp.output()))));
        }
        step(steps, "pool", true, I18n.tr("server.site.poolReady", Map.of("path", filePool.toString(), "socket", socket)));

        // 3. nginx: the site's PHP goes to its socket, its file drawn from its settings (SiteConfig: checked, a copy kept,
        //    nginx -t, put back if refused) before touching the rest; reloaded at step 5.
        boolean confChanged = false;
        if (!settings.phpSocket().equals(socket)) {
            SiteConfig.Outcome o;
            try {
                o = SiteConfig.write(domain, settings.withPhpSocket(socket), false);
            } catch (IOException e) {
                LOGGER.warning("[SiteUser] " + domain + "'s nginx file not drawn: " + e.getMessage());
                o = new SiteConfig.Outcome(e.getClass().getSimpleName(), null);
            }
            if (!o.ok()) {
                // The pool goes back as it was too: without the nginx configuration it would be no use.
                restorePool(filePool, poolBefore);
                os.run("/usr/sbin/service", "php_fpm", "reload");
                return failure(steps, I18n.tr("server.site.nginxInvalid", Map.of("output", SiteConfig.said(o.why()))));
            }
            confChanged = true;
            step(steps, "nginx", true, I18n.tr("server.site.nginxPoints", Map.of("socket", socket)));
        } else {
            step(steps, "nginx", true, I18n.tr("server.site.nginxAlready", Map.of("socket", socket)));
        }

        // 4. Owners and permissions. From here on there is no going back: we say what went wrong. The copies of the site's
        //    MySQL certificates only once nginx sends it to its own PHP (step 5): one group reads them, and until then
        //    the PHP of before still answers.
        List<String> errors = systemFiles(name, homeDir, !confChanged);
        step(steps, "files", errors.isEmpty(), errors.isEmpty()
                ? I18n.tr("server.site.filesDone", Map.of("user", name))
                : I18n.tr("server.site.filesErrors", Map.of("errors", String.join("; ", errors))));
        // The first start after the move from FreeBSD Web Panel: its accounts' own certificates placed now, its folder root's
        // (step 4), so that its own PHP reads them from the reload on (SitesBeforeUpdate.copiesAtIsolation).
        SitesBeforeUpdate.copiesAtIsolation(domain);

        // 5. nginx reloads the new configuration (VirtualHost's nginx, as SiteConfig tested it).
        if (confChanged) {
            VirtualHost.Outcome rn = VirtualHost.nginx.reload();
            step(steps, "reload", rn.ok(), rn.ok() ? I18n.tr("server.site.nginxReloaded")
                    : I18n.tr("server.site.nginxReloadFailed", Map.of("output", tail(rn.output()))));
            if (!rn.ok()) errors.add("nginx reload");
            // Its PHP is its own from now on: the copies with it, at once (nginx not reloaded: the PHP of before keeps them).
            else errors.addAll(copiesReadable(domain, name));
        }
        LOGGER.info("Site " + domain + " isolated as " + name + (errors.isEmpty() ? "" : " with errors: " + errors));
        return new JSONObject().put("success", errors.isEmpty()).put("site", domain).put("user", name).put("socket", socket)
                .put("steps", steps).putOpt("error", errors.isEmpty() ? null : I18n.tr("server.site.partial"));
    }

    /**
     * Owners and permissions of an isolated site: the site root root:www 751, public_html and
     * errors owned by the user with group www and nothing for others, its own tmp 700, logs
     * root:user with php_errors.log and cron.log its own. Used by isolation, and by "Fix
     * permissions" on an isolated site. Returns the errors, empty if everything went well.
     */
    static List<String> systemFiles(String name, Path homeDir) {
        return systemFiles(name, homeDir, true);
    }

    /**
     * As {@link #systemFiles(String, Path)}; the copies of the site's MySQL certificates given to its group only when
     * {@code copiesNow} (its PHP already its own: isolation gives them after nginx's reload).
     */
    static List<String> systemFiles(String name, Path homeDir, boolean copiesNow) {
        List<String> errors = new ArrayList<>();
        // Everything below the sites' folder is walked by name inside folders already open, never through a link and
        // never resolving a path again (SafeTree, security review 01/12/2026, F1/F3/F4/F14): the site's user, or a
        // PHP jail's root, may swap any folder of its own for a link while root works there.
        String site = homeDir.getFileName().toString();
        // The site root belongs to ROOT, 751: to root so that the site cannot rewrite it
        // (and it is the condition sshd requires to use it as ChrootDirectory, "all
        // components of the pathname are root-owned directories which are not writable by
        // group or others"); 751 and not 750 because with the owner taken by root there are
        // two parties left that must get in and only one group: www gets in through the
        // group (nginx reads), the site's user passes through the x bit for others.
        // Measured: with 750 the site's PHP no longer reaches its own files, and with
        // group = site nginx does not reach them. The x bit for others lets you pass, not
        // read: inside, every folder denies access on its own.
        errors.addAll(siteEntry(homeDir));
        // First what a jail's root could have left where only root writes, while the whole folder was mounted in its
        // jail (until stage 2 of SITE-JAIL-BOUNDARY.md): links, FIFOs, sockets in the folder, in logs/ and in ssl/.
        errors.addAll(guard(site));
        for (String sub : new String[] { "public_html", "errors", "filemanager_backups" }) {
            if (!Files.isDirectory(homeDir.resolve(sub), LinkOption.NOFOLLOW_LINKS)) continue;
            // Never a file with another name somewhere (a hard link IS the file): measured on the VM 28/11/2026,
            // "Fix permissions" gave a file of root's to the site's user through chown -R.
            files(errors, "tree", List.of(site, sub), name + ":www", "u+rwX,g+rX,g-w,o-rwx");
        }
        // The site's own entries of before at its root (20/12/2026): FreeBSD Web Panel ran every site's PHP as www, and a
        // folder or a file of www's there (a copy of its MySQL certificate, a configuration kept out of public_html) is one
        // its PHP read. Given to the site's user as public_html is, so that its own user still reads it: measured on the
        // rehearsal of the real server's move, a site's copy of its certificate in a folder of www's was unreadable from the
        // isolation on, and the site lost MySQL. The panel's folders, links, and what is neither www's nor the site's own
        // are left as they are.
        for (String[] own : ownOfBefore(name, homeDir))
            files(errors, own[1], List.of(site, own[0]), name + ":www", "u+rwX,g+rX,g-w,o-rwx");
        if (copiesNow) errors.addAll(copiesReadable(site, name));
        errors.addAll(siteTmp(name, homeDir));
        files(errors, "folder", List.of(site, "logs"), null, null);
        files(errors, "tree", List.of(site, "logs"), "root:" + name, "u+rwX,g+rX,g-w,o-rwx");
        errors.addAll(siteLogs(name, homeDir));
        return errors;
    }

    /**
     * The copies of the site's MySQL accounts' certificates read by its own group (SiteMysqlTls.readableBy), when
     * {@code name} is its user: a way back of an update gave them to www. What could not be done.
     */
    static List<String> copiesReadable(String site, String name) {
        Optional<User> own = siteUserOf(site);
        return own.isPresent() && own.get().name().equals(name) ? SiteMysqlTls.readableBy(site, own.get().gid()) : List.of();
    }

    /** A name at a site's root that ownOfBefore may give: printable ASCII without a slash, never "." or "..". */
    private static final Pattern OWN_NAME = Pattern.compile("[\\x21-\\x2E\\x30-\\x7E][\\x20-\\x2E\\x30-\\x7E]{0,254}");

    /**
     * The entries at a site's root that are its own of before: a folder ("tree": everything in it, a file with another
     * name left as it is) or a file with one name ("entry"), www's or already the site's user's, not one of the panel's
     * ({@link #SITE_FOLDERS}), never a link, never a FIFO, socket or device. {name, what} each, in name order. The site's
     * folder is root's by then (siteEntry): nobody else adds an entry or swaps one while it is read. Empty when it cannot
     * be read.
     */
    static List<String[]> ownOfBefore(String user, Path homeDir) {
        List<String[]> out = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(homeDir)) {
            for (Path p : ds) {
                String n = p.getFileName().toString();
                if (SITE_FOLDERS.contains(n) || !OWN_NAME.matcher(n).matches() || n.equals(".") || n.equals("..")) continue;
                PosixFileAttributes a = Files.readAttributes(p, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                String owner = a.owner().getName();
                if (!owner.equals("www") && !owner.equals(user)) continue;
                if (a.isDirectory()) out.add(new String[] { n, "tree" });
                else if (a.isRegularFile() && ((Number) Files.getAttribute(p, "unix:nlink", LinkOption.NOFOLLOW_LINKS)).intValue() == 1)
                    out.add(new String[] { n, "entry" });
            }
        } catch (IOException | RuntimeException e) {
            LOGGER.warning("[SiteUser] the entries of before at " + homeDir + " not read: " + e.getClass().getSimpleName());
            return List.of();
        }
        out.sort(java.util.Comparator.comparing((String[] x) -> x[0]));
        return out;
    }

    /**
     * The site's folder root:www 751 (systemFiles says why), never through a link (SafeTree). A move into a jail sets it
     * before the mounts too: the jail's copy of every folder on the way to a mount point takes the host's owner and
     * rights (PhpJails.mountPoint), and a new site's folder is root's alone (the panel's umask) until its isolation ends.
     * Until 05/12/2026 a new site on a server whose sites all run in jails got a copy root's alone in its jail, and its
     * PHP answered "File not found." until the panel's next start. The errors, if any.
     */
    static List<String> siteEntry(Path homeDir) {
        List<String> errors = new ArrayList<>();
        files(errors, "entry", List.of(homeDir.getFileName().toString()), "root:www", "751");
        return errors;
    }

    /**
     * The site's tmp/: made if it is missing, its user's alone (700), never through a link (SafeTree). A new site has
     * none until here: a move into a jail makes it before mounting it (SitePhp; until 05/12/2026 a new site's move
     * failed on it, and the site was taken away again). The errors, if any.
     */
    static List<String> siteTmp(String name, Path homeDir) {
        List<String> errors = new ArrayList<>();
        String site = homeDir.getFileName().toString();
        files(errors, "folder", List.of(site, "tmp"), null, null);
        files(errors, "tree", List.of(site, "tmp"), name + ":" + name, null);
        files(errors, "entry", List.of(site, "tmp"), null, "700");
        return errors;
    }

    /**
     * The site's own logs: site_logs/ its user's (750), php_errors.log and cron.log in it (640), and in logs/, which
     * stays root's so that the site does not rewrite nginx's history, the two links into it, so that a job or a pool
     * written with the old path keeps writing (as the site's user: nobody root follows them, root's newsyslog no longer
     * lists them). A file of before where a link goes is kept beside it (".before-site-logs"). The errors, if any.
     */
    static List<String> siteLogs(String name, Path homeDir) {
        List<String> errors = new ArrayList<>();
        String site = homeDir.getFileName().toString();
        files(errors, "folder", List.of(site, SITE_LOGS), null, null);
        // A link, FIFO or socket where a log goes (the jail's root writes in site_logs/ too): removed, the file made again.
        files(errors, "guard", List.of(site, SITE_LOGS), null, null);
        files(errors, "tree", List.of(site, SITE_LOGS), name + ":" + name, "u+rwX,g+rX,g-w,o-rwx");
        for (String logName : SITE_LOG_NAMES) {
            files(errors, "file", List.of(site, SITE_LOGS, logName), null, null);
            files(errors, "entry", List.of(site, SITE_LOGS, logName), name + ":" + name, "640");
        }
        files(errors, "folder", List.of(site, "logs"), null, null);
        // The folder only, not what is in it: nginx's workers must reach its logs by name (LOGS_MODE).
        files(errors, "entry", List.of(site, "logs"), "root:" + name, LOGS_MODE);
        for (String logName : SITE_LOG_NAMES) files(errors, "link", List.of(site, "logs", logName), LOG_LINKS.get(logName), null);
        return errors;
    }

    /** One SafeTree step; its errors added, the files left as they are (another name somewhere) said in the log. */
    private static void files(List<String> errors, String what, List<String> names, String owner, String mode) {
        SafeTree.Result r = os.files(what, names, owner, mode);
        if (!r.ok()) errors.add(what + " " + String.join("/", names) + ": " + r.errorText());
        // What the guard removed and the links made: said, the administrator may want to know a jail left a link there.
        if ((what.equals("guard") || what.equals("link")) && r.changes() != null && !r.changes().isEmpty())
            LOGGER.info("[SiteUser] DONE: " + String.join("; ", r.changes()));
        if (!r.otherNames().isEmpty())
            LOGGER.warning("Left as they are in " + String.join("/", names) + ", files with another name somewhere (a hard link): "
                    + r.otherNamesText());
    }

    /** "Fix permissions" on a site: if isolated, restores the isolation permissions; null if not. */
    public static List<String> fixPermissionsIfIsolated(String domain) {
        if (!VirtualHost.acceptableName(domain)) return null;
        Optional<User> u = siteUserOf(domain);
        Path homeDir = sites.resolve(domain);
        if (u.isEmpty() || !isolationDone(domain, u.get())) return null;
        return systemFiles(u.get().name(), homeDir);
    }

    /**
     * Isolation got to the end, in short form: the user has its own pool and the site root
     * belongs to root. It does not reread the nginx configuration like stateOf(), which is the
     * full definition used by the page: this is the quick form.
     *
     * Before the layout change the signal was "the folder belongs to the user". That no longer
     * holds, and it is not fixed by swapping the name: root also owns a folder just created by
     * the making of the site (CreateVhost) and never isolated. The pool, instead, exists only if isolation
     * went through its step; the two conditions together tell the three states apart (never
     * isolated, half isolated, isolated).
     */
    private static boolean isolationDone(String domain, User u) {
        return Files.isRegularFile(poolFile(domain, u))
                && os.owner(sites.resolve(domain)).map("root"::equals).orElse(false);
    }

    /** The site's pool file where its PHP runs: the host's php-fpm.d, or its jail's (PHP-JAILS.md). */
    static Path poolFile(String domain, User u) {
        String at = SitePhp.placement(domain);
        return at != null && !at.isEmpty() ? PhpJails.path(at).resolve("usr/local/etc/php-fpm.d/" + u.name() + ".conf") : pool.resolve(u.name() + ".conf");
    }

    /** A deleted site's pool in a PHP jail, copied beside its nginx file: what somebody wrote in it is not lost. What went wrong, or "". */
    private static String keepJailPools(String domain, String user, Path archive) {
        for (String version : PhpJails.present()) {
            Path jail = PhpJails.path(version), file = jail.resolve("usr/local/etc/php-fpm.d/" + user + ".conf");
            if (!JailFiles.isFile(jail, file)) continue;
            try {
                AtomicReplace.text(archive.resolve("php-fpm-" + user + "-php" + version + ".conf"), JailFiles.read(jail, file), "rw-------");
            } catch (IOException e) {
                LOGGER.warning("[SiteUser] " + domain + "'s pool in PHP " + version + "'s jail not copied into the archive: " + e.getMessage());
                return I18n.tr("server.site.poolNotRemoved", Map.of("site", domain, "error", e.getClass().getSimpleName()));
            }
        }
        return "";
    }

    /**
     * When the virtual host is deleted: the site's pool leaves php-fpm.d (into the deletion
     * archive) and php-fpm reloads. The user stays: it owns the site's folder, which the
     * deletion keeps, and if the site comes back it is found again. Removing the user would
     * leave files of a uid that the next user created could receive.
     */
    public static String removePool(String domain, Path archive) {
        Optional<User> u = siteUserOf(domain);
        if (u.isEmpty()) return "";
        String jails = keepJailPools(domain, u.get().name(), archive);
        Path filePool = pool.resolve(u.get().name() + ".conf");
        if (!Files.exists(filePool)) return jails;
        try {
            Files.move(filePool, archive.resolve("php-fpm-" + u.get().name() + ".conf"), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            LOGGER.warning("[SiteUser] " + domain + "'s pool " + filePool + " not moved to the archive: " + e.getMessage());
            return I18n.tr("server.site.poolNotRemoved", Map.of("site", domain, "error", e.getClass().getSimpleName()));
        }
        Outcome r = os.run("/usr/sbin/service", "php_fpm", "reload");
        // php-fpm does not remove the socket of a pool that is gone: it would stay a dead file.
        if (r.ok()) {
            try { Files.deleteIfExists(Path.of(socketOf(u.get().name()))); } catch (IOException ignored) { /* harmless */ }
        }
        return r.ok() ? I18n.tr("server.site.poolRemoved", Map.of("user", u.get().name()))
                      : I18n.tr("server.site.poolRemovedNoReload", Map.of("output", tail(r.output())));
    }

    // ===================== a deleted site's user =====================

    /**
     * A copy of the site's crontab in the deleted site's archive, read where it lives before its pool and its jail go:
     * pw userdel takes it away (VHOST-OVERHAUL.md stage 5). {@code placement}: where its PHP runs, read before its nginx
     * file left ("" the server, "8.4" a jail; SitePhp.placement); null when that could not be told: the server's, then
     * each jail's. What went wrong; "" when nothing, or when it has none.
     */
    public static String saveCrontab(String domain, Path archive, String placement) {
        Optional<User> u = siteUserOf(domain);
        if (u.isEmpty()) return "";
        String name = u.get().name();
        try {
            List<String> places = new ArrayList<>();
            places.add(placement == null ? "" : placement);
            if (placement == null) places.addAll(PhpJails.present());
            for (String at : places) {
                String text = at.isEmpty() ? hostCrontab(name) : JailCron.read(at, name);
                if (text == null || text.isBlank()) continue;
                AtomicReplace.text(archive.resolve("crontab-" + name + ".txt"), text, "rw-------");
                return "";
            }
            return "";
        } catch (IOException | RuntimeException e) {
            // Its words (a path, a value) in the log only; the page says what kind of failure it was (rule r19).
            LOGGER.log(java.util.logging.Level.WARNING, "[SiteUser] " + domain + ": the crontab of " + name + " not copied into the archive", e);
            return I18n.tr("server.site.crontabNotKept", Map.of("user", name, "error", e.getClass().getSimpleName()));
        }
    }

    /**
     * The user's crontab on the server, without crontab's header; null when none, or not a regular file (SmallFiles reads
     * without following a link).
     */
    static String hostCrontab(String user) {
        String t = org.daemoxcp.web.util.SmallFiles.read(CronAllow.tabs.resolve(user), CronManagement.READ_CEILING);
        return t == null ? null : JailCron.withoutHeader(t);
    }

    /**
     * A deleted site's user removed (VHOST-OVERHAUL.md stage 5), after its pool, its jail and its crontab's copy: what it
     * still runs stopped (a job of its crontab, a process its PHP left), the user removed with pw (never -r: its files
     * stay, as the site's folder does), then who may use crontab, pf and the limits written again without it. Its folder
     * becomes root's 0700: pw gives a new user the uid after the highest, which is this one's when it was the last made,
     * and with the folder's x for others that user would reach the kept files as their owner. A site made again with the
     * name gets the folder back with its own user (isolate). What went wrong, said; "" when nothing.
     */
    public static synchronized String removeUser(String domain) {
        List<String> problems = new ArrayList<>();
        Optional<User> u = siteUserOf(domain);
        if (u.isPresent() && validUserName(u.get().name()) && u.get().uid() >= 1000) {
            String name = u.get().name();
            // What still runs with its uid, stopped before the uid is free for the next user: -U what it started (its real
            // uid), -u what runs as it (its effective uid: a program of its, setuid, started by another). Its PHP's pool is
            // gone already; this is its cron jobs and what they left. pkill exits with 1 when there was nothing to stop.
            os.run("/bin/pkill", "-KILL", "-U", String.valueOf(u.get().uid()));
            os.run("/bin/pkill", "-KILL", "-u", String.valueOf(u.get().uid()));
            Outcome d = os.run("/usr/sbin/pw", "userdel", "-n", name);
            if (!d.ok()) {
                String said = tail(d.output());
                problems.add(I18n.tr("server.site.userNotRemoved", Map.of("user", name,
                        "output", said.isBlank() ? I18n.tr("server.site.pwSaidNothing") : said)));
            } else if (siteUserOf(domain).isPresent()) {
                // pw ended well and the user is still there (a passwd written back by another at the same moment): never
                // taken for removed, and said as what it is, not as pw's words (it has none).
                LOGGER.warning("[SiteUser] " + domain + "'s user " + name + ": pw userdel ended well, the user is still in the list of users");
                problems.add(I18n.tr("server.site.userStillThere", Map.of("user", name)));
            } else {
                afterUserLeft.run();
                LOGGER.info("[SiteUser] DONE: " + domain + "'s user " + name + " (uid " + u.get().uid() + ") removed, its files kept");
            }
        }
        // The kept folder closed, when there is one (a site whose folder was removed by hand has none to close).
        if (Files.exists(sites.resolve(domain), LinkOption.NOFOLLOW_LINKS)) {
            SafeTree.Result r = os.files("entry", List.of(domain), "root:wheel", "700");
            if (!r.ok()) problems.add(I18n.tr("server.site.folderNotClosed", Map.of("error", r.errorText())));
        }
        return String.join(" ", problems);
    }

    // ===================== utilities =====================

    /**
     * A new pool's socket, up to 30 s: PHP-FPM's reload lets the requests in flight end first, up to 10 s
     * (PhpFpmGraceful), and the new master makes the socket after that.
     */
    private static boolean waitForSocket(String socket) {
        for (int i = 0; i < 120; i++) {
            if (os.socketReady(socket)) return true;
            try { Thread.sleep(250); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
        }
        return false;
    }

    private static void restorePool(Path filePool, String previous) {
        try {
            if (previous == null) Files.deleteIfExists(filePool); else writeAtomically(filePool, previous);
        } catch (IOException e) {
            LOGGER.severe("Cannot restore " + filePool + ": " + e.getMessage());
        }
    }

    static void writeAtomically(Path file, String text) throws IOException {
        AtomicReplace.textKeepingRights(file, text, "rw-------");
    }

    private static void step(JSONArray steps, String who, boolean ok, String text) {
        steps.put(new JSONObject().put("step", who).put("ok", ok).put("text", text));
    }

    /** A step with, when it failed, why in the panel's log's words ("detail": English, never translated). */
    private static void step(JSONArray steps, String who, boolean ok, String text, String detail) {
        JSONObject s = new JSONObject().put("step", who).put("ok", ok).put("text", text);
        if (!ok && detail != null && !detail.isEmpty()) s.put("detail", detail);
        steps.put(s);
    }

    /** The last lines of a move's log (SitePhp's steps), for a failure's detail. */
    private static String lastLines(CharSequence log) {
        String[] lines = log.toString().strip().split("\n");
        if (lines.length == 0 || lines[0].isEmpty()) return "";
        return " (" + String.join(" | ", java.util.Arrays.copyOfRange(lines, Math.max(0, lines.length - 4), lines.length)) + ")";
    }

    private static JSONObject failure(JSONArray steps, String error) {
        return new JSONObject().put("success", false).put("error", error).put("steps", steps);
    }

    private static String tail(String output) {
        if (output == null) return "";
        String s = output.strip();
        return s.length() <= 1500 ? s : "…" + s.substring(s.length() - 1500);
    }

    // ===================== the real system =====================

    private static final class RealOs implements OsAccess {
        @Override public Outcome run(String... command) {
            org.daemoxcp.web.util.Shell.Result r = org.daemoxcp.web.util.Shell.run(java.time.Duration.ofSeconds(120), command);
            if (r.timedOut()) return new Outcome(false, "timeout: " + String.join(" ", command));
            if (r.exitCode() == -3) return new Outcome(false, "interrupted: " + String.join(" ", command));
            if (r.exitCode() == -2) return new Outcome(false, String.join(" ", command) + ": " + r.output());
            return new Outcome(r.exitCode() == 0, r.output());
        }

        @Override public boolean socketReady(String path) {
            try {
                return Files.readAttributes(Path.of(path), PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isOther();
            } catch (IOException e) {
                return false;
            }
        }

        @Override public Optional<String> owner(Path p) {
            try {
                return Optional.of(Files.readAttributes(p, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS).owner().getName());
            } catch (IOException | UnsupportedOperationException e) {
                return Optional.empty();
            }
        }

        @Override public SafeTree.Result files(String what, List<String> names, String owner, String mode) {
            return switch (what) {
                case "tree" -> SafeTree.tree(sites, names, owner, mode);
                case "entry" -> SafeTree.entry(sites, names, owner, mode);
                case "folder" -> SafeTree.folder(sites, names);
                case "file" -> SafeTree.file(sites, names);
                case "guard" -> SafeTree.guard(sites, names, names.size() == 1 ? SITE_FOLDERS
                                : names.size() == 2 && names.get(1).equals(SITE_LOGS) ? SITE_LOG_NAMES : null,
                        names.size() == 2 && names.get(1).equals("logs") ? LOG_LINKS : Map.of());
                case "link" -> SafeTree.link(sites, names, owner, BEFORE_SITE_LOGS);
                default -> throw new IllegalArgumentException(what);
            };
        }
    }
}
