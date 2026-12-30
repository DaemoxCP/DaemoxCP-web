package org.daemoxcp.web.system;

import org.json.JSONObject;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.GroupPrincipal;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.nio.file.attribute.UserPrincipalNotFoundException;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.logging.Logger;

/**
 * mysqld must be able to enter the folder of its certificates, or MySQL starts without TLS (25/11/2026).
 *
 * <p>Measured on the VM: the installer (MysqlScript) made /home/panel/configurations_files/mysql/ssl root:wheel 750,
 * and mysqld, which runs as the mysql user, could not reach its certificates. /var/log/mysql/error.log said "Failed to
 * set up SSL because of the following SSL library error: SSL_CTX_set_default_verify_paths failed", MySQL started
 * without TLS, and every SQL import (it connects with TLS and the client certificate) failed with "SSL is required but
 * the server doesn't support it". It only worked after a client certificate was made, which adds o+x to the folder,
 * and MySQL was restarted.
 *
 * <p>The installer now makes the folder root:mysql 750: mysqld reads, nobody else enters, and only root writes. At
 * every start, and before and after every TLS action of the panel, {@link #secure()} puts the folder and its files
 * back that way (28/11/2026: the panel's own chown -R had given them to mysql, see there). If something changed and
 * MySQL runs with TLS off, ALTER INSTANCE RELOAD TLS: MySQL reads its certificates again and turns TLS on without a
 * restart, and the connections already open are not touched (MySQL 8.4 manual, ALTER INSTANCE). A link in place of
 * the folder is left alone, and the second start finds nothing to do.
 */
public final class MysqlSslDir {

    private static final Logger LOGGER = Logger.getLogger(MysqlSslDir.class.getName());

    /** The folder of the certificates; a test points it elsewhere. */
    static Path dir = Path.of("/home/panel/configurations_files/mysql/ssl");

    /** The folder of the certificates, as the TLS page writes and reads it (a test's own when a test set it). */
    public static Path path() {
        return dir;
    }
    /** The user mysqld runs as, and its group. */
    static final String MYSQL = "mysql";

    private MysqlSslDir() {}

    /**
     * The subjectAltName line of MySQL's self-signed certificate: this machine (127.0.0.1, ::1, localhost) and the public
     * address. An address as IP, a name as DNS: an IPv6 address went as a DNS name before (only a dotted IPv4 counted
     * as an address), and no client would ever match it. Pure.
     */
    public static String subjectAltName(String publicHost) {
        StringBuilder san = new StringBuilder("subjectAltName = IP:127.0.0.1,IP:::1,DNS:localhost");
        String host = publicHost == null ? "" : publicHost.strip();
        if (host.isEmpty() || org.daemoxcp.web.util.HostLiteral.field(host) == null) return san.toString();
        String v6 = org.daemoxcp.web.util.HostLiteral.ipv6(host);
        if (v6 != null) {
            if (!v6.equals("::1")) san.append(",IP:").append(v6);
        } else if (host.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) {
            if (!host.equals("127.0.0.1")) san.append(",IP:").append(host);
        } else {
            san.append(",DNS:").append(host);
        }
        return san.toString();
    }

    /**
     * True when MySQL's certificate names all that {@link #subjectAltName} asks for. A site that follows the lines of the
     * databases page checks the server as 127.0.0.1: with a certificate without names (the installation's until
     * 27/12/2026, only CN=DaemoxCP-Web-Server) PHP refused it. Addresses compared as addresses, never by their text. Pure.
     */
    public static boolean names(java.security.cert.X509Certificate c, String publicHost) {
        if (c == null) return false;
        List<String> addresses = new ArrayList<>(), names = new ArrayList<>();
        try {
            var sans = c.getSubjectAlternativeNames();
            if (sans == null) return false;
            for (List<?> san : sans) {
                if (san.size() < 2 || !(san.get(1) instanceof String s)) continue;
                if (Integer.valueOf(7).equals(san.get(0))) addresses.add(address(s));
                else if (Integer.valueOf(2).equals(san.get(0))) names.add(s.toLowerCase(java.util.Locale.ROOT));
            }
            for (String want : subjectAltName(publicHost).replace("subjectAltName = ", "").split(",")) {
                boolean there = want.startsWith("IP:") ? addresses.contains(address(want.substring(3)))
                        : names.contains(want.substring("DNS:".length()).toLowerCase(java.util.Locale.ROOT));
                if (!there) return false;
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** An address in one spelling (2001:db8::1 and 2001:db8:0:0:0:0:0:1 are the same): it is a literal, no DNS is asked. */
    private static String address(String literal) throws java.net.UnknownHostException {
        return java.util.HexFormat.of().formatHex(java.net.InetAddress.getByName(literal).getAddress());
    }

    /** At every start (RootPartStart.bootRepairs), as root. */
    public static void ensureAtBoot() {
        try {
            if (secure()) reloadTls();
        } catch (Throwable t) {
            org.daemoxcp.web.db.MysqlLocal.notDone(LOGGER, "[MysqlSslDir] not applied", t);
        }
    }

    /**
     * Whether the mysql user can enter a folder with this owner, group and rights. Pure. The classes are checked in
     * the order the system checks them: as the owner only the owner's rights count, as a member of the group only the
     * group's, otherwise the others'.
     */
    static boolean mysqlCanEnter(String owner, String group, Set<PosixFilePermission> rights) {
        if (MYSQL.equals(owner)) return rights.contains(PosixFilePermission.OWNER_EXECUTE);
        if (MYSQL.equals(group)) return rights.contains(PosixFilePermission.GROUP_EXECUTE);
        return rights.contains(PosixFilePermission.OTHERS_EXECUTE);
    }

    /** The files mysqld reads (panel-ssl.cnf): group mysql. The server's key 0640, the certificates 0644. */
    static final Set<String> MYSQLD_READS = Set.of("ca-cert.pem", "server-cert.pem", "server-key.pem", MysqlCrl.FILE);

    /**
     * The folder as root keeps it, before root writes in it and at every start (28/11/2026). Until then every save of
     * MySQL's TLS options ran {@code chown -R mysql:mysql} on it, and root then wrote and chmodded files there that the
     * mysql user owned: measured on the VM, mysql made client/client-key.pem a link to a file of root's, and the "fix
     * client certificate permissions" button made that file readable by everyone (chmod follows links). Now:
     * <ul>
     *   <li>the folder root:mysql, rwxr-x--- (and o+x, which only lets one pass, when the work part reads accounts/, or
     *       when it had it): mysqld enters and reads, nobody but root writes;</li>
     *   <li>first the folder becomes root's, then what is in it is looked at: a link, or a file with another name
     *       somewhere (a hard link: FreeBSD lets any user make one to a file of root's on the same file system), is
     *       removed, never followed; the rest is lchowned;</li>
     *   <li>what mysqld reads (MYSQLD_READS) root:mysql, the key 0640 and the certificates 0644; the CA's key root:wheel
     *       0600 (mysqld never needs it: it only signs the client certificates, as root); anything else root:wheel
     *       without rights for the group and the others;</li>
     *   <li>client/ root's, read as before (as another folder: nobody but root writes in it, a link or a file with another
     *       name removed), until MysqlSharedCerts revokes what it holds and removes it, once every MySQL account has a
     *       certificate of its own and each site its copy (SiteUserGrants' thread, at the same start), making it root's
     *       alone first ({@link #secure(boolean)}): a site of FreeBSD Web Panel reads it, through the folder's o+x, until
     *       its copy is there (measured 20/12/2026 on the rehearsal of the real server's move: closed here, the sites
     *       lost MySQL for three minutes, until their copies came). Until 30/11/2026 it was readable by every user of the
     *       machine, its private key included, the sites' own users among them, then the work part's alone for the SQL
     *       import, which now connects with each account's own certificate;</li>
     *   <li>accounts/ (each MySQL account's own certificate, MysqlAccountCert): root:daemoxcp_work, each folder
     *       rwxr-x---, its files rw-r----- (the SQL import, in the work part, reads them); root's alone (rwx------,
     *       rw-------) where there is no work part;</li>
     *   <li>clients/ (Debezium's own folder; until 19/12/2026 the SSL page's certificates too, revoked and removed at
     *       the start by MysqlOldClientCerts) and each folder in it root:wheel 0700, keys 0600; crl/ (OpenSSL's database
     *       of the revoked certificates, MysqlCrl) root:wheel 0700, its files 0600; the CRL mysqld reads, ca-crl.pem,
     *       root:mysql 0644.</li>
     * </ul>
     * True if something changed. A folder that is a link, or missing, is left alone.
     */
    public static boolean secure() throws IOException {
        return secure(false);
    }

    /**
     * {@link #secure()}, with client/ root's alone when {@code shared} (rwx------, its files rw-------): MysqlSharedCerts'
     * step, right before it revokes what client/ holds and removes it. True if something changed.
     */
    public static boolean secure(boolean shared) throws IOException {
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return false;
        var lookup = dir.getFileSystem().getUserPrincipalLookupService();
        UserPrincipal root = lookup.lookupPrincipalByName("root");
        GroupPrincipal wheel = lookup.lookupPrincipalByGroupName("wheel");
        GroupPrincipal mysql;
        try {
            mysql = lookup.lookupPrincipalByGroupName(MYSQL);
        } catch (UserPrincipalNotFoundException e) {
            LOGGER.info("[MysqlSslDir] left as it is: " + dir + ": there is no mysql group on this system");
            return false;
        }
        GroupPrincipal work;
        try {
            work = lookup.lookupPrincipalByGroupName(workGroup);
        } catch (UserPrincipalNotFoundException e) {
            work = null;   // no work part: accounts/ is root's alone
        }
        List<String> done = new ArrayList<>();
        Set<PosixFilePermission> top = PosixFilePermissions.fromString("rwxr-x---");
        if (attributes(dir).permissions().contains(PosixFilePermission.OTHERS_EXECUTE)
                || work != null && Files.isDirectory(dir.resolve(MysqlAccountCert.FOLDER), LinkOption.NOFOLLOW_LINKS))
            top.add(PosixFilePermission.OTHERS_EXECUTE);
        set(dir, root, mysql, top, done);
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
            for (Path p : ds) {
                String name = p.getFileName().toString();
                if (removedIfLinked(p, done)) continue;
                if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                    if ("clients".equals(name)) clients(p, root, wheel, done);
                    else if (MysqlSharedCerts.FOLDER.equals(name)) {
                        if (shared) rootsAlone(p, root, wheel, done);
                        else kept(p, root, wheel, done);
                    }
                    else if (MysqlAccountCert.FOLDER.equals(name)) accounts(p, root, work == null ? wheel : work, work != null, done);
                    else if (MysqlCrl.DB.equals(name)) rootsAlone(p, root, wheel, done);
                    else kept(p, root, wheel, done);
                } else if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                    if ("server-key.pem".equals(name)) set(p, root, mysql, PosixFilePermissions.fromString("rw-r-----"), done);
                    else if (MYSQLD_READS.contains(name)) set(p, root, mysql, PosixFilePermissions.fromString("rw-r--r--"), done);
                    else set(p, root, wheel, PosixFilePermissions.fromString("rw-------"), done);
                }
            }
        }
        if (done.isEmpty()) return false;
        LOGGER.info("[MysqlSslDir] DONE: " + dir + ": " + String.join("; ", done));
        return true;
    }

    /** secure() for the TLS actions, before and after they write: false (and the reason in the log) if it failed. */
    public static boolean secureQuietly() {
        return secureQuietly(false);
    }

    /** {@link #secure(boolean)} quietly: false (and the reason in the log) if it failed. */
    public static boolean secureQuietly(boolean shared) {
        try {
            secure(shared);
            return true;
        } catch (Exception e) {
            LOGGER.warning("[MysqlSslDir] the folder of MySQL's certificates could not be made root's: " + e.getMessage());
            return false;
        }
    }

    /** clients/: root:wheel 0700, each user's folder too, keys 0600 and certificates 0644. */
    private static void clients(Path p, UserPrincipal root, GroupPrincipal wheel, List<String> done) throws IOException {
        set(p, root, wheel, PosixFilePermissions.fromString("rwx------"), done);
        try (DirectoryStream<Path> users = Files.newDirectoryStream(p)) {
            for (Path u : users) {
                if (removedIfLinked(u, done)) continue;
                if (!Files.isDirectory(u, LinkOption.NOFOLLOW_LINKS)) {
                    if (Files.isRegularFile(u, LinkOption.NOFOLLOW_LINKS)) set(u, root, wheel, PosixFilePermissions.fromString("rw-------"), done);
                    continue;
                }
                set(u, root, wheel, PosixFilePermissions.fromString("rwx------"), done);
                try (DirectoryStream<Path> files = Files.newDirectoryStream(u)) {
                    for (Path f : files) {
                        if (removedIfLinked(f, done) || !Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) continue;
                        set(f, root, wheel, PosixFilePermissions.fromString(f.getFileName().toString().endsWith("-key.pem")
                                ? "rw-------" : "rw-r--r--"), done);
                    }
                }
            }
        }
    }

    /** The work part's group: the SQL import runs there, as daemoxcp_work, and connects with accounts/. A test changes it. */
    static String workGroup = WorkPart.GROUP;

    /**
     * An account's folder in accounts/: root:daemoxcp_work, the folder rwxr-x---, its files rw-r----- (the work part
     * reads, nobody else); without a work part root:wheel, rwx------ and rw-------. A link, or a file with another name,
     * removed, never followed.
     */
    private static void account(Path p, UserPrincipal root, GroupPrincipal group, boolean workPart, List<String> done) throws IOException {
        set(p, root, group, PosixFilePermissions.fromString(workPart ? "rwxr-x---" : "rwx------"), done);
        try (DirectoryStream<Path> files = Files.newDirectoryStream(p)) {
            for (Path f : files) {
                if (removedIfLinked(f, done) || !Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) continue;
                set(f, root, group, PosixFilePermissions.fromString(workPart ? "rw-r-----" : "rw-------"), done);
            }
        }
    }

    /**
     * accounts/ (each MySQL account's own certificate, MysqlAccountCert, 19/12/2026). The folder and each account's
     * root:daemoxcp_work rwxr-x---, their files rw-r----- (the SQL import, in the work part,
     * connects with them); root:wheel rwx------ and rw------- without a work part. Anything else in it, a link or a file
     * with another name, removed, never followed.
     */
    private static void accounts(Path p, UserPrincipal root, GroupPrincipal group, boolean workPart, List<String> done) throws IOException {
        Set<PosixFilePermission> folder = PosixFilePermissions.fromString(workPart ? "rwxr-x---" : "rwx------");
        set(p, root, group, folder, done);
        try (DirectoryStream<Path> users = Files.newDirectoryStream(p)) {
            for (Path u : users) {
                if (removedIfLinked(u, done)) continue;
                if (!Files.isDirectory(u, LinkOption.NOFOLLOW_LINKS)) {
                    if (Files.isRegularFile(u, LinkOption.NOFOLLOW_LINKS)) set(u, root, group, PosixFilePermissions.fromString("rw-------"), done);
                    continue;
                }
                account(u, root, group, workPart, done);
            }
        }
    }

    /** crl/, and client/ when MysqlSharedCerts takes it: root:wheel 0700, its files 0600 (links and files with other names removed, never followed). */
    private static void rootsAlone(Path p, UserPrincipal root, GroupPrincipal wheel, List<String> done) throws IOException {
        set(p, root, wheel, PosixFilePermissions.fromString("rwx------"), done);
        try (DirectoryStream<Path> files = Files.newDirectoryStream(p)) {
            for (Path f : files) {
                if (removedIfLinked(f, done) || !Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) continue;
                set(f, root, wheel, PosixFilePermissions.fromString("rw-------"), done);
            }
        }
    }

    /** Another folder: root:wheel, its modes kept without write rights for the group and the others. */
    private static void kept(Path p, UserPrincipal root, GroupPrincipal wheel, List<String> done) throws IOException {
        Set<PosixFilePermission> m = attributes(p).permissions();
        m.removeAll(Set.of(PosixFilePermission.GROUP_WRITE, PosixFilePermission.OTHERS_WRITE));
        m.addAll(Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE));
        set(p, root, wheel, m, done);
        try (DirectoryStream<Path> files = Files.newDirectoryStream(p)) {
            for (Path f : files) {
                if (removedIfLinked(f, done) || !Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) continue;
                Set<PosixFilePermission> fm = attributes(f).permissions();
                fm.removeAll(Set.of(PosixFilePermission.GROUP_WRITE, PosixFilePermission.OTHERS_WRITE, PosixFilePermission.OWNER_EXECUTE,
                        PosixFilePermission.GROUP_EXECUTE, PosixFilePermission.OTHERS_EXECUTE));
                fm.addAll(Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
                set(f, root, wheel, fm, done);
            }
        }
    }

    /** A link, or a file with more than one name: removed (only this name), never followed. True if removed. */
    static boolean removedIfLinked(Path p, List<String> done) throws IOException {
        if (Files.isSymbolicLink(p)) {
            done.add("link " + p.getFileName() + " -> " + Files.readSymbolicLink(p) + " removed");
            Files.delete(p);
            return true;
        }
        if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) && ((Number) Files.getAttribute(p, "unix:nlink", LinkOption.NOFOLLOW_LINKS)).intValue() > 1) {
            done.add(p.getFileName() + " had another name (a hard link): this name removed");
            Files.delete(p);
            return true;
        }
        return false;
    }

    private static PosixFileAttributes attributes(Path p) throws IOException {
        return Files.getFileAttributeView(p, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).readAttributes();
    }

    /** Owner, group and rights of one entry, never through a link; what changed goes into {@code done}. */
    private static void set(Path p, UserPrincipal owner, GroupPrincipal group, Set<PosixFilePermission> rights, List<String> done)
            throws IOException {
        PosixFileAttributeView view = Files.getFileAttributeView(p, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        PosixFileAttributes a = view.readAttributes();
        if (a.isSymbolicLink()) throw new IOException(p + " became a link");
        String before = a.owner().getName() + ":" + a.group().getName() + " " + PosixFilePermissions.toString(a.permissions());
        if (!a.owner().equals(owner)) view.setOwner(owner);
        if (!a.group().equals(group)) view.setGroup(group);
        if (!a.permissions().equals(rights)) view.setPermissions(rights);
        String after = owner.getName() + ":" + group.getName() + " " + PosixFilePermissions.toString(rights);
        if (!before.equals(after)) done.add((p.equals(dir) ? "the folder" : dir.relativize(p).toString()) + " " + before + " -> " + after);
    }

    /** If MySQL runs with TLS off, the certificates read again; the outcome in the log. */
    static void reloadTls() throws Exception {
        if (!PackageServices.runsOrStarts("mysql-server")) {
            LOGGER.info("[MysqlSslDir] MySQL is not running: TLS starts with it");
            return;
        }
        String password = org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword();
        org.daemoxcp.web.db.MysqlLocal.ready(password);
        JSONObject before = MysqlTlsStatus.read(password);
        if ("enabled".equals(before.optString("tlsState"))) return;
        // Over MySQL's socket, checked to be MySQL's (MysqlLocal): it needs no TLS, which is off here.
        try (Connection c = org.daemoxcp.web.db.MysqlLocal.connect("root", password, "mysql", 5000); Statement st = c.createStatement()) {
            st.execute("ALTER INSTANCE RELOAD TLS");
        } catch (Exception e) {
            LOGGER.warning("[MysqlSslDir] LEFT: TLS is " + before.optString("tlsState") + " and ALTER INSTANCE RELOAD TLS failed ("
                    + e.getMessage() + "): restarting MySQL turns it on");
            return;
        }
        JSONObject after = MysqlTlsStatus.read(password);
        if ("enabled".equals(after.optString("tlsState")))
            LOGGER.info("[MysqlSslDir] DONE: MySQL had TLS off and has it on now, without a restart");
        else
            LOGGER.warning("[MysqlSslDir] LEFT: TLS still " + after.optString("tlsState") + " after ALTER INSTANCE RELOAD TLS: see"
                    + " /var/log/mysql/error.log");
    }
}
