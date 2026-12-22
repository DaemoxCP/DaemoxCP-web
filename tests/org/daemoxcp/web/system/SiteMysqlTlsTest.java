package org.daemoxcp.web.system;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Each site's copies of its MySQL accounts' certificates (SiteMysqlTls, MYSQL-ACCOUNT-CERTS.md stage 3), in a folder of
 * the test's own with a site's user of its own (a passwd file of the test's): the folder root:&lt;the site's group&gt;
 * rwxr-x---, each copy and the CA's rw-r----- with the panel's text; nothing written the second time; an account moved
 * to another site leaves the first and lands in the second; a file of no account, and a link, removed (the link itself,
 * never what it points to); a folder left; mysql_tls as a link, or a site's folder not root's alone, refused with
 * nothing written; a site the panel no longer has emptied, its folder kept; an account without its certificate in the
 * panel's store gets no copy; the list unknown, nothing done; the copies an update's way back gave to www read by the
 * site's group again (readableBy). Then: the backups leave the folder out, its jail mount
 * read-only, the lists of the site's folders, and the writers in the sources.
 * Run as root on the VM (it gives files to a group); created by Pietro Giuseppe D'Amico.
 */
public class SiteMysqlTlsTest {

    private static int failures = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failures++;
    }

    static final int GID_SHOP = 4371, GID_BLOG = 4372;
    static final String SHOP = "shop.example.net", BLOG = "blog.example.net", GONE = "gone.example.net";

    public static void main(String[] args) throws Exception {
        Path base = Files.createTempDirectory("site-mysql-tls");
        Path keepSites = SiteUser.sites, keepPasswd = SiteUser.passwd, keepSsl = MysqlSslDir.dir;
        try {
            Path sites = base.resolve("sites");
            Files.createDirectories(sites);
            for (String s : List.of(SHOP, BLOG, GONE)) {
                Files.createDirectory(sites.resolve(s));
                Files.setPosixFilePermissions(sites.resolve(s), PosixFilePermissions.fromString("rwxr-x--x"));
            }
            Files.writeString(base.resolve("passwd"), "shop_example_net:*:" + GID_SHOP + ":" + GID_SHOP + ":" + SiteUser.COMMENT + SHOP + ":"
                    + sites.resolve(SHOP) + ":/usr/sbin/nologin\n" + "blog_example_net:*:" + GID_BLOG + ":" + GID_BLOG + ":" + SiteUser.COMMENT + BLOG + ":"
                    + sites.resolve(BLOG) + ":/usr/sbin/nologin\n" + "gone_example_net:*:4373:4373:" + SiteUser.COMMENT + GONE + ":"
                    + sites.resolve(GONE) + ":/usr/sbin/nologin\n");
            SiteUser.sites = sites;
            SiteUser.passwd = base.resolve("passwd");
            MysqlSslDir.dir = base.resolve("ssl");
            for (String u : List.of("u_shop1", "u_shop2", "u_blog")) {
                Files.createDirectories(MysqlAccountCert.of(u));
                Files.writeString(MysqlAccountCert.client(u), "-----BEGIN CERTIFICATE-----\n" + u + "\n-----END CERTIFICATE-----\n");
                Files.writeString(MysqlAccountCert.ca(u), "-----BEGIN CERTIFICATE-----\nthe CA\n-----END CERTIFICATE-----\n");
            }
            copies(sites);
            wayBack(sites);
            refusals(sites);
        } finally {
            SiteUser.sites = keepSites;
            SiteUser.passwd = keepPasswd;
            MysqlSslDir.dir = keepSsl;
            delete(base);
        }
        pure();
        sources();
        System.out.println(failures == 0 ? "\nALL OK" : "\n" + failures + " FAILED");
        if (failures > 0) System.exit(1);
    }

    static void copies(Path sites) throws Exception {
        System.out.println("\n== The copies as the list says");
        List<String> all = List.of(SHOP, BLOG);
        Map<String, String> ours = new LinkedHashMap<>();
        ours.put("u_shop1", SHOP);
        ours.put("u_shop2", SHOP);
        ours.put("u_blog", BLOG);
        ours.put("u_none", null);
        ours.put("u_missing", SHOP);
        List<String> done = SiteMysqlTls.sync(ours, all);
        Path tls = SiteMysqlTls.of(SHOP);
        check("the site's folder root:<its group> rwxr-x---", state(tls).equals("root " + GID_SHOP + " rwxr-x---"));
        check("  each account's copy and the CA's root:<its group> rw-r-----, the panel's text (" + done.size() + " changes)",
                state(SiteMysqlTls.copy(SHOP, "u_shop1")).equals("root " + GID_SHOP + " rw-r-----")
                        && Files.readString(SiteMysqlTls.copy(SHOP, "u_shop1")).equals(Files.readString(MysqlAccountCert.client("u_shop1")))
                        && Files.readString(SiteMysqlTls.copy(SHOP, "u_shop2")).equals(Files.readString(MysqlAccountCert.client("u_shop2")))
                        && state(SiteMysqlTls.ca(SHOP)).equals("root " + GID_SHOP + " rw-r-----")
                        && Files.readString(SiteMysqlTls.ca(SHOP)).equals(Files.readString(MysqlAccountCert.ca("u_shop1")))
                        && state(SiteMysqlTls.copy(BLOG, "u_blog")).equals("root " + GID_BLOG + " rw-r-----"));
        check("  an account without its certificate in the panel's store: no copy; one of no site: in none",
                !Files.exists(SiteMysqlTls.copy(SHOP, "u_missing")) && names(tls).equals(List.of("ca.pem", "u_shop1.pem", "u_shop2.pem"))
                        && names(SiteMysqlTls.of(BLOG)).equals(List.of("ca.pem", "u_blog.pem")));
        check("the second time: nothing written", SiteMysqlTls.sync(ours, all).isEmpty());
        Files.writeString(MysqlAccountCert.client("u_shop1"), "-----BEGIN CERTIFICATE-----\nu_shop1 renewed\n-----END CERTIFICATE-----\n");
        Files.setPosixFilePermissions(SiteMysqlTls.copy(SHOP, "u_shop2"), PosixFilePermissions.fromString("rw-r--r--"));
        done = SiteMysqlTls.sync(ours, all);
        check("a certificate renewed: its copy replaced; a copy readable by all: closed again (" + done + ")",
                Files.readString(SiteMysqlTls.copy(SHOP, "u_shop1")).contains("renewed") && state(SiteMysqlTls.copy(SHOP, "u_shop2")).endsWith("rw-r-----")
                        && done.size() == 2);

        ours.put("u_shop2", BLOG);
        done = SiteMysqlTls.sync(ours, all);
        check("an account moved to another site: gone from the first, in the second with its group (" + done + ")",
                !Files.exists(SiteMysqlTls.copy(SHOP, "u_shop2")) && state(SiteMysqlTls.copy(BLOG, "u_shop2")).equals("root " + GID_BLOG + " rw-r-----"));

        Path outside = sites.resolve("outside.txt");
        Files.writeString(outside, "root's own file");
        Files.writeString(tls.resolve("stale.pem"), "a copy of before");
        Files.createSymbolicLink(tls.resolve("u_link.pem"), outside);
        Files.createDirectory(tls.resolve("a-folder"));
        Files.writeString(tls.resolve(".ca.pem.0123456789abcdef.new"), "a write in progress");
        done = SiteMysqlTls.sync(ours, all);
        check("a file of no account and a link removed, the link itself (" + done + ")", !Files.exists(tls.resolve("stale.pem"))
                && !Files.exists(tls.resolve("u_link.pem"), LinkOption.NOFOLLOW_LINKS) && Files.readString(outside).equals("root's own file"));
        check("  a folder left (said in the log), a write in progress left to its writer", Files.isDirectory(tls.resolve("a-folder"))
                && Files.exists(tls.resolve(".ca.pem.0123456789abcdef.new")));
        Files.delete(tls.resolve("a-folder"));
        Files.delete(tls.resolve(".ca.pem.0123456789abcdef.new"));

        ours.remove("u_shop1");
        ours.remove("u_shop2");
        done = SiteMysqlTls.sync(ours, all);
        check("a site left with no account: its folder empty, kept (it stays mounted)", Files.isDirectory(tls) && names(tls).isEmpty());

        SiteMysqlTls.add(SHOP, "u_shop1");
        check("one account placed at once (a new account, before the list says so)", names(tls).equals(List.of("ca.pem", "u_shop1.pem"))
                && state(SiteMysqlTls.copy(SHOP, "u_shop1")).equals("root " + GID_SHOP + " rw-r-----"));
        ours.put("u_shop1", SHOP);

        Files.createDirectory(SiteMysqlTls.of(GONE));
        Files.writeString(SiteMysqlTls.of(GONE).resolve("u_gone.pem"), "a site deleted keeps its folder");
        done = SiteMysqlTls.sync(ours, all);
        check("a site the panel no longer has (its folder kept): its copies removed, its folder left (" + done + ")",
                Files.isDirectory(SiteMysqlTls.of(GONE)) && names(SiteMysqlTls.of(GONE)).isEmpty() && names(tls).equals(List.of("ca.pem", "u_shop1.pem")));
        // A new file takes its folder's group on FreeBSD: the group asked of JailFiles is given all the same where the
        // folder's is another (a folder of before whose group was not yet set right).
        Path other = sites.resolve("group-of-the-test.txt");
        JailFiles.replace(sites, other, "x", "rw-r-----", GID_BLOG);
        check("a file JailFiles writes takes the group asked, not its folder's (" + state(other) + ", the folder's " + state(sites) + ")",
                state(other).equals("root " + GID_BLOG + " rw-r-----") && !state(sites).contains(" " + GID_BLOG + " "));
        Files.delete(other);
        check("the list or the sites unknown: nothing done", SiteMysqlTls.sync(null, all).isEmpty() && SiteMysqlTls.sync(ours, null).isEmpty()
                && names(tls).equals(List.of("ca.pem", "u_shop1.pem")));
    }

    /**
     * The copies an update's way back gave to www (FreeBSD Web Panel's PHP), read by the site's own group again the moment
     * its PHP runs as its own user (readableBy, from SiteUser.systemFiles): measured on 20/12/2026, the sites lost MySQL
     * for more than ten minutes, until the start's Kafka work was over and sync wrote the copies again.
     */
    static void wayBack(Path sites) throws Exception {
        System.out.println("\n== After an update's way back: the copies www's");
        Path tls = SiteMysqlTls.of(SHOP);
        var groups = sites.getFileSystem().getUserPrincipalLookupService();
        String before = Files.readString(SiteMysqlTls.copy(SHOP, "u_shop1"));
        Path notes = tls.resolve("notes.txt");
        Files.writeString(notes, "the administrator's");
        Path outside = sites.resolve("outside-way-back.txt");
        Files.writeString(outside, "root's own file");
        Files.setPosixFilePermissions(outside, PosixFilePermissions.fromString("rw-------"));
        Files.createSymbolicLink(tls.resolve("u_link2.pem"), outside);
        for (Path p : List.of(tls, SiteMysqlTls.copy(SHOP, "u_shop1"), SiteMysqlTls.ca(SHOP), notes))
            Files.getFileAttributeView(p, java.nio.file.attribute.PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS)
                    .setGroup(groups.lookupPrincipalByGroupName("www"));
        Files.setPosixFilePermissions(SiteMysqlTls.ca(SHOP), PosixFilePermissions.fromString("rw-r--r--"));
        String outsideBefore = state(outside), notesBefore = state(notes);
        List<String> errors = SiteMysqlTls.readableBy(SHOP, GID_SHOP);
        check("the folder and each copy root:<the site's group> again, the copies rw-r----- (" + errors + ")", errors.isEmpty()
                && state(tls).equals("root " + GID_SHOP + " rwxr-x---") && state(SiteMysqlTls.copy(SHOP, "u_shop1")).equals("root " + GID_SHOP + " rw-r-----")
                && state(SiteMysqlTls.ca(SHOP)).equals("root " + GID_SHOP + " rw-r-----"));
        check("  their text as it was; a file of another name and a link left, never what the link points to",
                Files.readString(SiteMysqlTls.copy(SHOP, "u_shop1")).equals(before) && state(notes).equals(notesBefore)
                        && state(outside).equals(outsideBefore) && Files.isSymbolicLink(tls.resolve("u_link2.pem")));
        Files.delete(notes);
        Files.delete(tls.resolve("u_link2.pem"));
        Files.delete(outside);
        delete(SiteMysqlTls.of(BLOG));
        check("  a site without the folder: nothing made", SiteMysqlTls.readableBy(BLOG, GID_BLOG).isEmpty()
                && !Files.exists(SiteMysqlTls.of(BLOG), LinkOption.NOFOLLOW_LINKS));
        check("  the copies' names: the CA's and an account's only", SiteMysqlTls.panelName("ca.pem") && SiteMysqlTls.panelName("u_shop1.pem")
                && !SiteMysqlTls.panelName("notes.txt") && !SiteMysqlTls.panelName("../x.pem") && !SiteMysqlTls.panelName(".pem"));
    }

    static void refusals(Path sites) throws Exception {
        System.out.println("\n== Where root never writes");
        Map<String, String> ours = Map.of("u_blog", BLOG);
        Path tls = SiteMysqlTls.of(BLOG);
        delete(tls);
        Path elsewhere = sites.getParent().resolve("elsewhere");
        Files.createDirectory(elsewhere);
        Files.setPosixFilePermissions(elsewhere, PosixFilePermissions.fromString("rwx------"));
        String elsewhereBefore = state(elsewhere);
        Files.createSymbolicLink(tls, elsewhere);
        SiteMysqlTls.sync(ours, List.of(BLOG));
        check("mysql_tls a link: refused, nothing written where it points, its owner, group and mode as they were (" + state(elsewhere) + ")",
                Files.isSymbolicLink(tls) && names(elsewhere).isEmpty() && state(elsewhere).equals(elsewhereBefore));
        Files.delete(tls);

        Files.setPosixFilePermissions(sites.resolve(BLOG), PosixFilePermissions.fromString("rwxrwx--x"));
        SiteMysqlTls.sync(ours, List.of(BLOG));
        boolean refusedOpen = !Files.exists(tls, LinkOption.NOFOLLOW_LINKS);
        boolean threw = false;
        try { SiteMysqlTls.add(BLOG, "u_blog"); } catch (java.io.IOException e) { threw = e.getMessage().contains("not root's alone"); }
        check("a site's folder others may write in: nothing made in it, nor placed at once", refusedOpen && threw && !Files.exists(tls, LinkOption.NOFOLLOW_LINKS));
        Files.setPosixFilePermissions(sites.resolve(BLOG), PosixFilePermissions.fromString("rwxr-x--x"));
        Files.setOwner(sites.resolve(BLOG), sites.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName("nobody"));
        SiteMysqlTls.sync(ours, List.of(BLOG));
        check("  a site's folder not root's: nothing made in it", !Files.exists(tls, LinkOption.NOFOLLOW_LINKS));
        Files.setOwner(sites.resolve(BLOG), sites.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName("root"));
        boolean badName = false;
        try { SiteMysqlTls.add("../etc", "u_blog"); } catch (java.io.IOException e) { badName = true; }
        check("  a name not of a site's form: refused", badName);
        SiteMysqlTls.sync(ours, List.of(BLOG));
        check("  root's again: made", state(tls).equals("root " + GID_BLOG + " rwxr-x---") && names(tls).equals(List.of("ca.pem", "u_blog.pem")));
    }

    static void pure() {
        System.out.println("\n== The jail, the backups, the site's folders");
        Path folder = Path.of("/home/panel/" + SHOP);
        List<String> lines = SitePhp.fstabLines("8.5", folder);
        check("four lines in the jail's fstab, mysql_tls read-only and nosuid (" + lines.get(lines.size() - 1) + ")", lines.size() == 4
                && lines.get(3).equals(folder + "/mysql_tls " + PhpJails.path("8.5") + folder + "/mysql_tls nullfs ro,nosuid 0 0")
                && lines.subList(0, 3).stream().allMatch(l -> l.contains(" nullfs rw,nosuid 0 0")));
        check("  mount(8) given ro,nosuid for it, nosuid for the others", SitePhp.mountFlags("mysql_tls").equals("ro,nosuid")
                && SitePhp.mountFlags("public_html").equals("nosuid"));
        List<List<String>> p = SiteFiles.zipPasses(List.of("logs", "mysql_tls", "public_html", "ssl"), true);
        check("the backups leave mysql_tls out, by the site's user and by root", !p.get(0).contains("mysql_tls") && !p.get(1).contains("mysql_tls")
                && p.get(0).equals(List.of("logs", "public_html")) && p.get(1).equals(List.of("ssl"))
                && !SiteFiles.zipPasses(List.of("mysql_tls", "public_html"), false).get(1).contains("mysql_tls"));
        check("one of the site's folders, which the guard keeps free of links", SiteUser.SITE_FOLDERS.contains("mysql_tls"));
    }

    static void sources() throws Exception {
        System.out.println("\n== The writers, in the sources");
        String j = "src/main/java/org/daemoxcp/web/system/";
        String accounts = Files.readString(Path.of(j + "MysqlAccounts.java"));
        check("the sites' copies as the list says after every rule applied: all accounts, one, one forgotten",
                accounts.indexOf("        copies(ours);\n        return new Done(") > 0 && accounts.contains("        if (any) copies(ours);\n")
                        && accounts.contains("        copies(withKnownSites(panel.get(), sites.get()));\n"));
        check("  a new account's copy placed at once, after its certificate", accounts.indexOf("SiteMysqlTls.add(site, user);")
                > accounts.indexOf("String done = MysqlAccountCert.ensure(user, site);"));
        String user = Files.readString(Path.of(j + "SiteUser.java"));
        int files = user.indexOf("static List<String> systemFiles(String name, Path homeDir, boolean copiesNow) {");
        int step4 = user.indexOf("List<String> errors = systemFiles(name, homeDir, !confChanged);");
        int reload = user.indexOf("VirtualHost.Outcome rn = VirtualHost.nginx.reload();", step4);
        check("\"Fix permissions\" and a site in a jail give the copies to the site's group at once (SiteUser.systemFiles)",
                files > 0 && user.indexOf("if (copiesNow) errors.addAll(copiesReadable(site, name));", files) > files
                        && user.contains("return systemFiles(name, homeDir, true);")
                        && user.contains("? SiteMysqlTls.readableBy(site, own.get().gid()) : List.of();"));
        check("  isolation on the server's PHP: only after nginx sends the site to its own PHP, never with a failed reload",
                step4 > 0 && reload > step4 && user.indexOf("            if (!rn.ok()) errors.add(\"nginx reload\");\n            // Its PHP is its own"
                        + " from now on: the copies with it, at once (nginx not reloaded: the PHP of before keeps them).\n            else"
                        + " errors.addAll(copiesReadable(domain, name));\n", reload) > reload
                        && user.split("copiesReadable\\(", -1).length - 1 == 3);
        String jails = Files.readString(Path.of(j + "PhpJails.java"));
        check("at every start, once the jails run: each site's mysql_tls mounted where it is not", jails.indexOf("SitePhp.threeMountsAtBoot();") >= 0
                && jails.indexOf("SitePhp.mysqlTlsAtBoot();") > jails.indexOf("SitePhp.threeMountsAtBoot();"));
        String php = Files.readString(Path.of(j + "SitePhp.java"));
        check("  a site moved into a jail: its mysql_tls made before the mounts", php.indexOf("ready.addAll(mysqlTlsFolder(domain, u));") >= 0
                && php.indexOf("ready.addAll(mysqlTlsFolder(domain, u));") < php.indexOf("for (String sub : SiteUser.IN_JAIL_ALL) PhpJails.mountPoint(jail, folder.resolve(sub));")
                && php.contains("for (String sub : SiteUser.IN_JAIL_ALL.reversed()) {"));
    }

    /** Owner, group number and permissions of a file, without following a link. */
    static String state(Path p) throws Exception {
        if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return "missing";
        var a = Files.readAttributes(p, java.nio.file.attribute.PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        return a.owner().getName() + " " + Files.getAttribute(p, "unix:gid", LinkOption.NOFOLLOW_LINKS) + " " + PosixFilePermissions.toString(a.permissions());
    }

    static List<String> names(Path dir) throws Exception {
        try (var s = Files.list(dir)) {
            return s.map(x -> x.getFileName().toString()).sorted().toList();
        }
    }

    static void delete(Path p) throws Exception {
        if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return;
        if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) try (var s = Files.list(p)) { for (Path x : s.toList()) delete(x); }
        Files.delete(p);
    }
}
