package org.daemoxcp.web.security;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.regex.Pattern;

/**
 * The names the root part reads from where they were stored (the panel's database, its own files, /etc/passwd, a
 * configuration a page writes) before putting them into a command, a path or a configuration file (stage 3 of
 * PRIVILEGE-SEPARATION.md, 27/11/2026, as DaemoxCP Mail's SafeNames).
 *
 * <p>A stored name is not the root part's own data: it was written once from a page, maybe before the privilege
 * separation, or by hand. The panel checks a name when a page sends it, but the root part must not rely on whoever
 * wrote it: it checks the name again where it uses it, and a name that does not pass is not used. A database name
 * like {@code x;command} would otherwise reach a {@code sh -c} as root, a site user {@code ../x} a path.
 *
 * <p>The forms are those the panel itself gives the names when it creates them, never wider: letters, digits and a
 * few signs, never a slash, never a character the shell or a configuration reads in a special way, and never a
 * leading {@code -} (a name after a command never becomes one of its options).
 */
public final class SafeNames {

    private SafeNames() {}

    /** A virtual host's name as the panel creates it: never "." or "..", never a slash (VirtualHost). */
    private static final Pattern SITE = Pattern.compile("[A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?");
    /** A site's FreeBSD user as the panel creates it (SiteUser): lowercase, digits and _. */
    private static final Pattern SITE_USER = Pattern.compile("[a-z_][a-z0-9_]{0,31}");
    /** A MySQL user: the panel's site users and the connectors' cdc_ users, 32 characters at most (MySQL's limit). */
    private static final Pattern MYSQL_USER = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.-]{0,31}");
    /** A MySQL database as the panel creates it: letters, digits and _ (SecurityUtils), 64 at most (MySQL's limit). */
    private static final Pattern MYSQL_DATABASE = Pattern.compile("[A-Za-z0-9_]{1,64}");
    /** A package's name as pkg prints it. */
    private static final Pattern PACKAGE = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9._+-]{0,63}");
    /** A service's name as rc.d knows it (/etc/rc.d, /usr/local/etc/rc.d). */
    private static final Pattern SERVICE = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.-]{0,63}");
    /** A host name: labels of letters, digits and hyphens, separated by dots (RFC 1035, and xn-- for RFC 5890). */
    private static final Pattern HOST_NAME = Pattern.compile(
            "(?=.{1,253}$)(?:[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?\\.)*[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?");
    /** A file's name in a folder the panel keeps (imports, exports, backups). */
    private static final Pattern FILE_NAME = Pattern.compile("[A-Za-z0-9_](?:[A-Za-z0-9._+-]{0,254})");
    /** One piece of an absolute path. */
    private static final Pattern PATH_PIECE = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9._+-]{0,254}|\\.[A-Za-z0-9_][A-Za-z0-9._+-]{0,253}");

    public static boolean site(String s) {
        return s != null && SITE.matcher(s).matches();
    }

    public static boolean siteUser(String s) {
        return s != null && SITE_USER.matcher(s).matches();
    }

    public static boolean mysqlUser(String s) {
        return s != null && MYSQL_USER.matcher(s).matches();
    }

    public static boolean mysqlDatabase(String s) {
        return s != null && MYSQL_DATABASE.matcher(s).matches();
    }

    public static boolean packageName(String s) {
        return s != null && PACKAGE.matcher(s).matches();
    }

    public static boolean service(String s) {
        return s != null && SERVICE.matcher(s).matches();
    }

    public static boolean hostName(String s) {
        return s != null && HOST_NAME.matcher(s).matches();
    }

    public static boolean fileName(String s) {
        return s != null && FILE_NAME.matcher(s).matches() && !s.contains("..");
    }

    /**
     * An absolute path written by hand (a configuration's datadir, a log): pieces of letters, digits and {@code ._+-},
     * never {@code .} or {@code ..}, never a character the shell reads (space, quote, $, ;, newline...).
     */
    public static boolean absolutePath(String s) {
        if (s == null || s.length() < 2 || s.length() > 1024 || !s.startsWith("/")) return false;
        String rest = s.endsWith("/") ? s.substring(1, s.length() - 1) : s.substring(1);
        if (rest.isEmpty()) return false;
        for (String piece : rest.split("/", -1))
            if (!PATH_PIECE.matcher(piece).matches()) return false;
        return true;
    }

    /**
     * A path inside a folder: the pieces are appended to the base and the result, normalised, must stay under the base.
     * A piece with a slash, {@code ..} or empty does not even get this far. Only the text is looked at: whoever opens
     * the path must not follow a link there (NOFOLLOW), as SiteFiles does.
     *
     * @throws IllegalArgumentException if the path would leave the base
     */
    public static Path under(Path base, String... parts) {
        Path b = base.normalize();
        Path p = b;
        for (String part : parts) {
            if (part == null || part.isEmpty() || part.contains("/") || part.contains("\0") || part.equals(".") || part.equals(".."))
                throw new IllegalArgumentException("invalid path piece");
            p = p.resolve(part);
        }
        p = p.normalize();
        if (!p.startsWith(b) || p.equals(b)) throw new IllegalArgumentException("path outside " + b);
        return p;
    }

    /**
     * A file directly in {@code folder}, given by its name or by its whole path (as a page that listed the folder sends
     * it back): the name must be a file name, the parent the folder itself, and the file a regular file, not a link.
     *
     * @throws IllegalArgumentException otherwise
     */
    public static Path fileIn(Path folder, String nameOrPath) throws IOException {
        if (nameOrPath == null) throw new IllegalArgumentException("no file");
        Path given = Path.of(nameOrPath);
        String name = given.getFileName() == null ? "" : given.getFileName().toString();
        if (!fileName(name)) throw new IllegalArgumentException("not a file name: " + name);
        Path dir = folder.toAbsolutePath().normalize();
        if (given.getNameCount() > 1 || given.isAbsolute()) {
            Path parent = given.toAbsolutePath().normalize().getParent();
            if (!dir.equals(parent)) throw new IllegalArgumentException("not in " + dir);
        }
        Path p = dir.resolve(name);
        if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException("not a regular file in " + dir);
        return p;
    }
}
