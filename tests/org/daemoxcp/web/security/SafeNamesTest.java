package org.daemoxcp.web.security;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * The shapes the root part checks again where it uses a stored name (SafeNames, stage 3 of the privilege separation,
 * 27/11/2026). Each one must accept every name the panel itself gives, and refuse what a shell, a path or a
 * configuration reads in a special way: a character of the shell, a leading "-", "..", a slash, a line break.
 *
 *   (D=$(mktemp -d) && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.security.SafeNamesTest)
 */
public class SafeNamesTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    /** The texts a stored name must never be: what the shell, a path or a configuration reads in a special way. */
    static final List<String> HOSTILE = List.of("", "-x", "--help", "a;b", "a b", "a$(id)", "a`id`", "a|b", "a&b", "a>b", "a'b",
            "a\"b", "a\\b", "a\nb", "a\rb", "a\tb", "../x", "a/b", "..", ".", "a\0b", "a,b", "a=b", "a{b}", "a*b", "a?b");

    static boolean noneOf(java.util.function.Predicate<String> p, List<String> texts) {
        for (String t : texts) if (p.test(t)) { System.out.println("           accepted: " + t.replace("\n", "\\n").replace("\0", "\\0")); return false; }
        return true;
    }

    public static void main(String[] args) throws Exception {
        System.out.println("== 1. The names the panel gives pass ==");
        check("sites: example.net, a-b.example.net, xn--bcher-kva.example, 192.0.2.10", List.of("example.net", "a-b.example.net",
                "xn--bcher-kva.example", "192.0.2.10", "a").stream().allMatch(SafeNames::site));
        check("site users: site1_example_net, _www, a", List.of("site1_example_net", "_www", "a").stream().allMatch(SafeNames::siteUser));
        check("MySQL users: user_abc123, cdc_shop, app.user-1", List.of("user_abc123", "cdc_shop", "app.user-1", "u").stream().allMatch(SafeNames::mysqlUser));
        check("MySQL databases: db_r3rhk7n, Shop2026, a", List.of("db_r3rhk7n", "Shop2026", "a").stream().allMatch(SafeNames::mysqlDatabase));
        check("packages: mysql84-server, php84-pdo_mysql, py312-fail2ban, gtk+3", List.of("mysql84-server", "php84-pdo_mysql",
                "py312-fail2ban", "gtk+3", "nginx").stream().allMatch(SafeNames::packageName));
        check("services: nginx, php_fpm, mysql-server, daemoxcp_web", List.of("nginx", "php_fpm", "mysql-server", "daemoxcp_web")
                .stream().allMatch(SafeNames::service));
        check("host names: update.FreeBSD.org, localhost, panel.example.com", List.of("update.FreeBSD.org", "localhost",
                "panel.example.com").stream().allMatch(SafeNames::hostName));
        check("file names: shop-27-11-2026-10-30am.sql, my.cnf.backup.1795700000, a_b+c.sql.gz", List.of("shop-27-11-2026-10-30am.sql",
                "my.cnf.backup.1795700000", "a_b+c.sql.gz").stream().allMatch(SafeNames::fileName));
        check("absolute paths: /var/db/mysql, /var/db/mysql/, /var/run/php-fpm/site1.sock, /a/.hidden",
                List.of("/var/db/mysql", "/var/db/mysql/", "/var/run/php-fpm/site1.sock", "/a/.hidden").stream().allMatch(SafeNames::absolutePath));

        System.out.println("\n== 2. What a shell, a path or a configuration reads in a special way does not ==");
        check("sites", noneOf(SafeNames::site, HOSTILE) && !SafeNames.site("a-") && !SafeNames.site(".a") && !SafeNames.site("x".repeat(254)));
        check("site users", noneOf(SafeNames::siteUser, HOSTILE) && !SafeNames.siteUser("Upper") && !SafeNames.siteUser("1abc")
                && !SafeNames.siteUser("x".repeat(33)));
        check("MySQL users", noneOf(SafeNames::mysqlUser, HOSTILE) && !SafeNames.mysqlUser("x".repeat(33)));
        check("MySQL databases", noneOf(SafeNames::mysqlDatabase, HOSTILE) && !SafeNames.mysqlDatabase("a-b") && !SafeNames.mysqlDatabase("a.b")
                && !SafeNames.mysqlDatabase("x".repeat(65)));
        check("packages", noneOf(SafeNames::packageName, HOSTILE) && !SafeNames.packageName("x".repeat(65)));
        check("services", noneOf(SafeNames::service, HOSTILE));
        check("host names", noneOf(SafeNames::hostName, HOSTILE) && !SafeNames.hostName("a..b") && !SafeNames.hostName("-a.b")
                && !SafeNames.hostName("a.b.") && !SafeNames.hostName("a_b"));
        check("file names", noneOf(SafeNames::fileName, HOSTILE) && !SafeNames.fileName("a..b") && !SafeNames.fileName(".hidden"));
        check("absolute paths", noneOf(SafeNames::absolutePath, HOSTILE) && !SafeNames.absolutePath("relative/x") && !SafeNames.absolutePath("/")
                && !SafeNames.absolutePath("/a/../etc") && !SafeNames.absolutePath("/a/./b") && !SafeNames.absolutePath("/a//b")
                && !SafeNames.absolutePath("/a b") && !SafeNames.absolutePath("/a;b") && !SafeNames.absolutePath("/a$(id)")
                && !SafeNames.absolutePath("/-x") && !SafeNames.absolutePath("/a\nb"));
        check("nothing accepts null", !SafeNames.site(null) && !SafeNames.siteUser(null) && !SafeNames.mysqlUser(null)
                && !SafeNames.mysqlDatabase(null) && !SafeNames.packageName(null) && !SafeNames.service(null) && !SafeNames.hostName(null)
                && !SafeNames.fileName(null) && !SafeNames.absolutePath(null));

        System.out.println("\n== 3. A path inside a folder ==");
        Path base = Path.of("/home/panel/sql_imports");
        check("under: a piece stays in the folder", SafeNames.under(base, "a.sql").equals(base.resolve("a.sql")));
        check("  a piece with .., a slash, a NUL or empty: refused", throwsIae(() -> SafeNames.under(base, ".."))
                && throwsIae(() -> SafeNames.under(base, "a/b")) && throwsIae(() -> SafeNames.under(base, ""))
                && throwsIae(() -> SafeNames.under(base, "a\0b")) && throwsIae(() -> SafeNames.under(base, (String) null)));

        Path dir = Files.createTempDirectory("safe-names");
        Path other = Files.createTempDirectory("safe-names-other");
        try {
            Path good = Files.writeString(dir.resolve("shop.sql"), "SELECT 1;");
            Files.writeString(other.resolve("secret.sql"), "x");
            Files.createSymbolicLink(dir.resolve("link.sql"), other.resolve("secret.sql"));
            Files.createDirectory(dir.resolve("folder.sql"));
            check("fileIn: by its name", SafeNames.fileIn(dir, "shop.sql").equals(good.toAbsolutePath().normalize()));
            check("  by its whole path, as the page's list gives it", SafeNames.fileIn(dir, good.toString()).equals(good.toAbsolutePath().normalize()));
            check("  a file of another folder, by its path: refused", throwsIae(() -> SafeNames.fileIn(dir, other.resolve("secret.sql").toString())));
            check("  ../ from the folder: refused", throwsIae(() -> SafeNames.fileIn(dir, dir.resolve("../" + other.getFileName() + "/secret.sql").toString())));
            check("  a link in the folder: refused (a link is not one of the folder's files)", throwsIae(() -> SafeNames.fileIn(dir, "link.sql")));
            check("  a folder, a file that is not there, a name that is not one: refused", throwsIae(() -> SafeNames.fileIn(dir, "folder.sql"))
                    && throwsIae(() -> SafeNames.fileIn(dir, "none.sql")) && throwsIae(() -> SafeNames.fileIn(dir, "a;b.sql"))
                    && throwsIae(() -> SafeNames.fileIn(dir, "/etc/master.passwd")) && throwsIae(() -> SafeNames.fileIn(dir, null)));
        } finally {
            try (var w = Files.walk(dir)) { w.sorted(java.util.Comparator.reverseOrder()).forEach(x -> x.toFile().delete()); }
            try (var w = Files.walk(other)) { w.sorted(java.util.Comparator.reverseOrder()).forEach(x -> x.toFile().delete()); }
        }

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    interface Action { void run() throws Exception; }

    static boolean throwsIae(Action a) {
        try {
            a.run();
            return false;
        } catch (IllegalArgumentException e) {
            return true;
        } catch (Exception e) {
            return false;
        }
    }
}
