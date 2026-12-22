package org.daemoxcp.web.system;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Logger;

/**
 * A site's copies of the certificates of the MySQL accounts it uses (MYSQL-ACCOUNT-CERTS.md stage 3, 19/12/2026), in
 * {@code /home/panel/<site>/mysql_tls/}: root:&lt;the site's group&gt; rwxr-x---, with {@code <user>.pem} for each of
 * its accounts (the certificate and its key in one file, which mysqli, PDO and the mysql client take as both) and
 * {@code ca.pem} (what checks MySQL's server certificate), each rw-r-----. Inside the site's open_basedir, outside
 * public_html (nginx never serves it), mounted read-only into the site's PHP jail at the same path (SitePhp). Only the
 * site's user reads it; nobody but root writes it.
 *
 * <p>Root writes there only when the site's folder is root's and closed to the others (root:www 751, as SiteUser makes
 * it): then no other user can put a link on the way. Even so every folder is opened without following a link, and a
 * file is replaced through a new one moved over it (JailFiles), never followed.
 *
 * <p>What it holds is what the panel's list says: each account given to the site its file, nothing else. An account
 * moved to another site, or deleted, loses its file here at the next change of the list (MysqlAccounts calls
 * {@link #sync} after each); a site with no account keeps its folder empty (it stays mounted). A site deleted keeps its
 * folder (VirtualHost.delete): its copies go at the same time (MysqlAccounts.siteGone), and at every start for every
 * folder that is no longer a site's. The site's backups leave this folder out (SiteFiles.zipPasses): the panel makes it
 * again, and a key must not travel in an archive.
 */
public final class SiteMysqlTls {

    private static final Logger LOGGER = Logger.getLogger(SiteMysqlTls.class.getName());

    private SiteMysqlTls() {}

    /** The CA's copy in a site's folder. */
    public static final String CA = "ca.pem";
    /** What follows an account's name in its copy's name. */
    public static final String SUFFIX = ".pem";
    static final Set<PosixFilePermission> FOLDER_MODE = PosixFilePermissions.fromString("rwxr-x---");
    static final String FILE_MODE = "rw-r-----";

    /** The site's folder of copies. */
    public static Path of(String site) {
        return SiteUser.sites.resolve(site).resolve(SiteUser.MYSQL_TLS);
    }

    /** An account's copy in its site: what the site's PHP names as both its certificate and its key. */
    public static Path copy(String site, String user) {
        return of(site).resolve(user + SUFFIX);
    }

    /** The CA's copy in the site's folder: what the site's PHP checks MySQL's server certificate with. */
    public static Path ca(String site) {
        return of(site).resolve(CA);
    }

    /**
     * Every site of the panel as the list says ({@code ours}: account to its site, null for none, the sites the panel
     * no longer has already read as none; {@code sites}: the panel's sites): each its accounts' copies and the CA's, and
     * nothing else; then the folders of sites no longer the panel's emptied. Nothing done when either is unknown. What
     * changed, for the log; a site that could not be done is said in the log and does not stop the others. Root only.
     */
    public static synchronized List<String> sync(Map<String, String> ours, List<String> sites) {
        List<String> done = new ArrayList<>();
        if (ours == null || sites == null) return done;
        for (String site : sites) {
            if (!VirtualHost.acceptableName(site)) continue;
            List<String> users = new ArrayList<>();
            for (Map.Entry<String, String> e : ours.entrySet())
                if (site.equals(e.getValue()) && org.daemoxcp.web.security.SafeNames.mysqlUser(e.getKey())
                        && Files.isRegularFile(MysqlAccountCert.client(e.getKey()), LinkOption.NOFOLLOW_LINKS)) users.add(e.getKey());
            try {
                done.addAll(place(site, users));
            } catch (IOException e) {
                LOGGER.warning("[SiteMysqlTls] " + site + ": the copies of its MySQL accounts' certificates not made: " + e.getMessage());
            }
        }
        done.addAll(emptyOthers(sites));
        return done;
    }

    /** One account's copy placed in its site at once (made for it by MysqlAccounts.requireFor, before the list says so). */
    public static synchronized void add(String site, String user) throws IOException {
        if (!VirtualHost.acceptableName(site) || !org.daemoxcp.web.security.SafeNames.mysqlUser(user)) throw new IOException("not a site or an account");
        Optional<SiteUser.User> u = SiteUser.siteUserOf(site);
        if (u.isEmpty()) throw new IOException(site + " has no user of its own");
        Path dir = folder(site, u.get().gid());
        write(dir, user + SUFFIX, read(MysqlAccountCert.client(user)), u.get().gid());
        write(dir, CA, read(MysqlAccountCert.ca(user)), u.get().gid());
    }

    /** The site's folder holding exactly these accounts' copies (and the CA's when there is one): what changed. */
    static List<String> place(String site, List<String> users) throws IOException {
        List<String> done = new ArrayList<>();
        Path dir = SiteUser.sites.resolve(site);
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return done;
        Optional<SiteUser.User> u = SiteUser.siteUserOf(site);
        if (u.isEmpty()) {
            if (!users.isEmpty()) throw new IOException("the site has no user of its own: its PHP could not read a copy");
            return done;
        }
        int gid = u.get().gid();
        if (users.isEmpty() && !Files.exists(of(site), LinkOption.NOFOLLOW_LINKS)) return done;
        Path tls = folder(site, gid);
        Set<String> want = new LinkedHashSet<>();
        for (String user : users) {
            if (write(tls, user + SUFFIX, read(MysqlAccountCert.client(user)), gid)) done.add(site + ": " + user + SUFFIX + " placed");
            want.add(user + SUFFIX);
        }
        if (!users.isEmpty()) {
            if (write(tls, CA, read(MysqlAccountCert.ca(users.get(0))), gid)) done.add(site + ": " + CA + " placed");
            want.add(CA);
        }
        for (JailFiles.Entry e : JailFiles.list(SiteUser.sites, tls, n -> !want.contains(n) && !leftover(n))) {
            if (e.folder()) {
                LOGGER.warning("[SiteMysqlTls] " + site + ": a folder in " + SiteUser.MYSQL_TLS + "/ (" + e.name() + "), not the panel's: left alone");
                continue;
            }
            if (JailFiles.delete(SiteUser.sites, tls.resolve(e.name()))) done.add(site + ": " + e.name() + " removed");
        }
        return done;
    }

    /**
     * The site's folder of copies, made if missing, root:gid rwxr-x---, never through a link; only when the site's own
     * folder is root's and closed to the others (or nobody else could have put a link on the way).
     */
    static Path folder(String site, int gid) throws IOException {
        Path siteDir = SiteUser.sites.resolve(site);
        PosixFileAttributes s = Files.readAttributes(siteDir, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!s.isDirectory()) throw new IOException("the site's folder is not a folder");
        if (!"root".equals(s.owner().getName()) || s.permissions().contains(PosixFilePermission.GROUP_WRITE)
                || s.permissions().contains(PosixFilePermission.OTHERS_WRITE))
            throw new IOException("the site's folder is not root's alone (" + s.owner().getName() + " " + PosixFilePermissions.toString(s.permissions())
                    + "): nothing written in it");
        Path tls = siteDir.resolve(SiteUser.MYSQL_TLS);
        try {
            Files.createDirectory(tls, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        } catch (java.nio.file.FileAlreadyExistsException ignored) {
            // There already: checked below like one just made.
        }
        PosixFileAttributeView v = Files.getFileAttributeView(tls, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        PosixFileAttributes a = v.readAttributes();
        if (!a.isDirectory()) throw new IOException(SiteUser.MYSQL_TLS + " is not a folder");
        if (!"root".equals(a.owner().getName())) v.setOwner(tls.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName("root"));
        Object group = Files.getAttribute(tls, "unix:gid", LinkOption.NOFOLLOW_LINKS);
        if (!(group instanceof Integer g) || g != gid)
            v.setGroup(tls.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByGroupName(String.valueOf(gid)));
        if (!a.permissions().equals(FOLDER_MODE)) v.setPermissions(FOLDER_MODE);
        return tls;
    }

    /**
     * The copies already in the site's folder read by its own group, the moment its PHP runs as its own user
     * (SiteUser.systemFiles): the folder root:gid rwxr-x---, each copy of the panel's (the CA's and an account's, a file
     * of root's, never a link) root:gid rw-r-----; their text as it is, nothing made when the folder is not there. What
     * could not be done. Measured on 20/12/2026, on the rehearsal of the real server's update: an update's way back gives
     * the copies to www, which FreeBSD Web Panel's PHP runs as; at the next first start every site ran as its own user and
     * could not read its copy, so it lost MySQL until the start's Kafka work was over and the copies were written again
     * (sync), more than ten minutes.
     */
    public static synchronized List<String> readableBy(String site, int gid) {
        List<String> errors = new ArrayList<>();
        if (!VirtualHost.acceptableName(site) || !Files.isDirectory(of(site), LinkOption.NOFOLLOW_LINKS)) return errors;
        try {
            Path tls = folder(site, gid);
            for (JailFiles.Entry e : JailFiles.list(SiteUser.sites, tls, SiteMysqlTls::panelName)) {
                if (e.folder()) continue;
                Path f = tls.resolve(e.name());
                PosixFileAttributeView v = Files.getFileAttributeView(f, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
                PosixFileAttributes a = v.readAttributes();
                if (!a.isRegularFile() || !"root".equals(a.owner().getName())) continue;
                Object group = Files.getAttribute(f, "unix:gid", LinkOption.NOFOLLOW_LINKS);
                if (!(group instanceof Integer g) || g != gid)
                    v.setGroup(f.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByGroupName(String.valueOf(gid)));
                if (!PosixFilePermissions.toString(a.permissions()).equals(FILE_MODE)) v.setPermissions(PosixFilePermissions.fromString(FILE_MODE));
            }
        } catch (IOException e) {
            errors.add(SiteUser.MYSQL_TLS + ": " + e.getMessage());
        }
        return errors;
    }

    /** The name of a copy the panel writes: the CA's, or an account's. */
    static boolean panelName(String name) {
        return name.equals(CA) || name.endsWith(SUFFIX)
                && org.daemoxcp.web.security.SafeNames.mysqlUser(name.substring(0, name.length() - SUFFIX.length()));
    }

    /** One file of the folder as this text, root:gid rw-r-----: written only when it differs; true when it was. */
    static boolean write(Path tls, String name, String text, int gid) throws IOException {
        Path file = tls.resolve(name);
        if (JailFiles.isFile(SiteUser.sites, file)) {
            PosixFileAttributes a = Files.readAttributes(file, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            Object group = Files.getAttribute(file, "unix:gid", LinkOption.NOFOLLOW_LINKS);
            if (a.isRegularFile() && "root".equals(a.owner().getName()) && group instanceof Integer g && g == gid
                    && PosixFilePermissions.toString(a.permissions()).equals(FILE_MODE) && text.equals(JailFiles.read(SiteUser.sites, file)))
                return false;
        }
        JailFiles.replace(SiteUser.sites, file, text, FILE_MODE, gid);
        return true;
    }

    /** The folders of sites no longer the panel's (a site deleted keeps its folder): their copies removed. */
    static List<String> emptyOthers(List<String> sites) {
        List<String> done = new ArrayList<>();
        List<JailFiles.Entry> all;
        try {
            all = JailFiles.list(SiteUser.sites, SiteUser.sites, n -> VirtualHost.acceptableName(n) && !sites.contains(n));
        } catch (IOException e) {
            LOGGER.warning("[SiteMysqlTls] the sites' folder not read: " + e.getMessage());
            return done;
        }
        for (JailFiles.Entry folder : all) {
            if (!folder.folder()) continue;
            Path tls = of(folder.name());
            try {
                if (!Files.isDirectory(tls, LinkOption.NOFOLLOW_LINKS)) continue;
                for (JailFiles.Entry e : JailFiles.list(SiteUser.sites, tls, n -> !leftover(n)))
                    if (!e.folder() && JailFiles.delete(SiteUser.sites, tls.resolve(e.name()))) done.add(folder.name() + " (no longer a site): " + e.name() + " removed");
            } catch (NoSuchFileException ignored) {
                // Gone meanwhile.
            } catch (IOException e) {
                LOGGER.warning("[SiteMysqlTls] " + folder.name() + ": its old copies not removed: " + e.getMessage());
            }
        }
        return done;
    }

    /** A new file of a write still in progress, or left by one that stopped (JailFiles removes those itself). */
    static boolean leftover(String name) {
        return name.startsWith(".") && name.endsWith(".new");
    }

    private static String read(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException(file.getFileName() + " of the account is not there");
        return Files.readString(file, StandardCharsets.US_ASCII);
    }
}
