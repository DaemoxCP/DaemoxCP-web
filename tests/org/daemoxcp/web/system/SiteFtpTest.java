package org.daemoxcp.web.system;

import org.daemoxcp.web.Main;
import org.daemoxcp.web.db.DatabaseManager;
import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * The FTP users page's root side (SiteFtp) and what the FTP server is made of (FtpJail, FtpServer), with the server off:
 * a temporary folder, a passwd of its own, a temporary database. Nothing is installed, no jail is started.
 *
 * Run it from an empty folder containing "database/" (the SQLite path is relative), as the other tests with a database.
 */
public class SiteFtpTest {

    static int failures = 0;

    static void check(boolean ok, String what) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failures++;
    }

    static JSONObject user(String domain, String name) { return new JSONObject().put("domain", domain).put("name", name); }

    static JSONArray addresses(String... a) {
        JSONArray out = new JSONArray();
        for (String s : a) out.put(new JSONObject().put("address", s).put("label", ""));
        return out;
    }

    static List<String> audit() throws Exception {
        List<String> out = new ArrayList<>();
        try (Statement s = Main.dbManager.get_connection().createStatement(); ResultSet r = s.executeQuery("SELECT action, detail, actor, ip FROM audit_log ORDER BY id")) {
            while (r.next()) out.add(r.getString(1) + "|" + r.getString(2) + "|" + r.getString(3) + "|" + r.getString(4));
        }
        return out;
    }

    public static void main(String[] args) throws Exception {
        Path base = Files.createTempDirectory("site-ftp-");
        org.daemoxcp.web.i18n.I18n.setCurrent("en");
        Main.dbManager = new DatabaseManager();
        if (Main.dbManager.check_tables() < 2) { Main.dbManager.create_tables(); Main.dbManager.insert_data_default(); }
        try (Statement st = Main.dbManager.get_connection().createStatement()) {
            st.executeUpdate("CREATE TABLE IF NOT EXISTS audit_log (id INTEGER PRIMARY KEY AUTOINCREMENT, created_at DATETIME NOT NULL,"
                    + " actor TEXT, action TEXT NOT NULL, detail TEXT, ip TEXT)");
        }
        VirtualHost.vhosts = Files.createDirectories(base.resolve("vhosts"));
        VirtualHost.sites = SiteUser.sites = Files.createDirectories(base.resolve("sites"));
        SiteUser.vhosts = VirtualHost.vhosts;
        for (String s : List.of("one.example.net", "two.example.net", "shared.example.net")) {
            Files.writeString(VirtualHost.vhosts.resolve(s + ".conf"), "server { server_name " + s + "; }\n");
            Files.createDirectories(SiteUser.sites.resolve(s).resolve("public_html"));
        }
        SiteUser.passwd = Files.writeString(base.resolve("passwd"), "root:*:0:0:Charlie &:/root:/bin/sh\n"
                + line("one.example.net", 20001) + line("two.example.net", 20002));
        FtpUsers.state = base.resolve("ftp-users.json");
        FtpUsers.tableFile = base.resolve("ftp-clients.list");
        FtpServer.state = base.resolve("ftp.json");
        FtpServer.touchPf = false;
        // The jail's files too: on a server with the FTP server on, this wrote its real fstab (30/12/2026).
        java.nio.file.Path usual = FtpJail.conf;
        FtpJail.conf = Files.createDirectories(base.resolve("conf"));
        // The file manager's worker as this user: the change to the site's own is root's.
        SiteFiles.launcher = (argv, env, in, to, limit) -> SiteFiles.launch(argv.subList(argv.indexOf("/") + 1, argv.size()), env, in, to, limit);

        System.out.println("== The page's reading ==");
        check(SiteUser.siteUserOf("one.example.net").isPresent() && SiteUser.siteUserOf("shared.example.net").isEmpty(), "the bench: two sites with their own user, one without");
        JSONObject s = SiteFtp.state("198.51.100.9");
        check(s.optBoolean("success") && !s.getJSONObject("server").getBoolean("on") && s.getJSONArray("users").isEmpty(), "at first: the server off, no user");
        check(s.getJSONArray("sites").toList().equals(List.of("one.example.net", "two.example.net")), "the sites offered: only those with their own user");
        check("198.51.100.9".equals(s.getString("you")), "the address of who asks, for its button");
        check(FtpServer.pfPorts() == null, "pf: no port while the server is off");

        System.out.println("\n== A user added, changed, stopped, removed ==");
        JSONObject made = SiteFtp.add(user("one.example.net", "designer").put("folder", "shop/images").put("addresses", addresses("198.51.100.7", "2001:db8:1::/64")), "admin", "198.51.100.9");
        String password = made.optString("password");
        check(made.optBoolean("success") && password.matches("[A-Za-z2-9]{24}") && "designer".equals(made.getString("name")), "added, its password of 24 characters said");
        java.nio.file.Path mine = SiteUser.sites.resolve("one.example.net/public_html");
        check(Files.isDirectory(mine.resolve("shop/images")) && PosixFilePermissions.toString(Files.getPosixFilePermissions(mine.resolve("shop/images"))).endsWith("---")
                && !made.getJSONArray("users").getJSONObject(0).getBoolean("folderMissing"), "  its folder was not there: made, closed to everybody else");
        String kept = Files.readString(FtpUsers.state);
        check(!kept.contains(password) && kept.contains("designer"), "  the password is not in the file, only its hash");
        check(PosixFilePermissions.toString(Files.getPosixFilePermissions(FtpUsers.state)).equals("rw-------"), "  the file is its owner's alone");
        check(!SiteFtp.state("").toString().contains(password) && !SiteFtp.state("").toString().contains(FtpUsers.read().users().get(0).hash()), "  neither the password nor its hash in what the page reads");
        JSONObject again = SiteFtp.add(user("two.example.net", "designer").put("folder", "").put("addresses", new JSONArray()), "admin", "");
        check(!again.optBoolean("success") && !again.has("password"), "the same name for another site: refused");
        check(!SiteFtp.add(user("shared.example.net", "other").put("folder", "").put("addresses", new JSONArray()), "admin", "").optBoolean("success"), "a site without its own user: refused");
        for (String bad : List.of("Ab", "Designer", "1abc", "a:b", "root:x", "a b c", "", "x".repeat(33)))
            check(!SiteFtp.add(user("one.example.net", bad).put("folder", "").put("addresses", new JSONArray()), "admin", "").optBoolean("success"), "the name \"" + bad + "\": refused");
        for (String bad : List.of("..", "../two.example.net", "/etc", "a//b", ".git", "a/../b", "a/", "a:b", "a/b/c/d/e/f/g/h/i"))
            check(!SiteFtp.add(user("one.example.net", "other").put("folder", bad).put("addresses", new JSONArray()), "admin", "").optBoolean("success"), "the folder \"" + bad + "\": refused");
        for (String bad : List.of("office.example.net", "1.2.3", "198.51.100.7/24", "0.0.0.0/0", "::/0", "x"))
            check(!SiteFtp.add(user("one.example.net", "other").put("folder", "").put("addresses", addresses(bad)), "admin", "").optBoolean("success"), "the address \"" + bad + "\": refused");
        Files.createSymbolicLink(mine.resolve("elsewhere"), base);
        Files.writeString(mine.resolve("page.html"), "x");
        for (String bad : List.of("elsewhere", "elsewhere/new", "page.html", "page.html/new")) {
            JSONObject no = SiteFtp.add(user("one.example.net", "other").put("folder", bad).put("addresses", new JSONArray()), "admin", "");
            check(!no.optBoolean("success") && !no.optString("error").contains("{"), "a folder that is a link or a file, \"" + bad + "\": refused");
        }
        check(!Files.exists(base.resolve("new")), "  nothing made through the link");
        check(FtpUsers.read().users().size() == 1, "  none of them written");
        Files.delete(mine.resolve("shop/images"));
        check(SiteFtp.state("").getJSONArray("users").getJSONObject(0).getBoolean("folderMissing"), "its folder removed: the page says so");
        JSONObject back = SiteFtp.change(user("one.example.net", "designer").put("folder", "shop/images").put("addresses", addresses("198.51.100.7", "2001:db8:1::/64")), "admin", "");
        check(back.optBoolean("success") && Files.isDirectory(mine.resolve("shop/images")), "  saved again: made again");

        check(FtpServer.namesOf("one.example.net").equals(List.of("designer")) && FtpServer.namesOf("two.example.net").isEmpty(), "whose they are, for the window that deletes a site");
        check(VirtualHost.deletionPreview("one.example.net", false).body().getJSONArray("ftpUsers").toList().equals(List.of("designer")), "  the window names them");
        String hash = FtpUsers.read().users().get(0).hash();
        JSONObject c = SiteFtp.change(user("one.example.net", "designer").put("folder", "").put("addresses", addresses("203.0.113.5")), "admin", "");
        FtpUsers.User u = FtpUsers.read().users().get(0);
        check(c.optBoolean("success") && u.folder().isEmpty() && u.addresses().size() == 1 && u.addresses().get(0).address().equals("203.0.113.5") && u.hash().equals(hash), "changed: its folder and addresses, the password the same");
        check(!SiteFtp.change(user("two.example.net", "designer").put("folder", "").put("addresses", new JSONArray()), "admin", "").optBoolean("success"), "  asked for another site: refused");
        check(!SiteFtp.change(user("one.example.net", "designer").put("folder", "x"), "admin", "").optBoolean("success"), "  without its addresses: refused, never opened to everyone by a request not whole");
        check(SiteFtp.change(user("one.example.net", "designer").put("on", false), "admin", "").optBoolean("success") && !FtpUsers.read().users().get(0).on(), "stopped");
        check(SiteFtp.change(user("one.example.net", "designer").put("on", true), "admin", "").optBoolean("success") && FtpUsers.read().users().get(0).on(), "let in again");
        JSONObject p = SiteFtp.password(user("one.example.net", "designer"), "admin", "");
        check(p.optBoolean("success") && !p.getString("password").equals(password) && !FtpUsers.read().users().get(0).hash().equals(hash), "a new password: another, and the hash with it");
        check(SiteFtp.remove(user("one.example.net", "designer"), "admin", "").optBoolean("success") && FtpUsers.read().users().isEmpty(), "removed");
        check(!SiteFtp.remove(user("one.example.net", "designer"), "admin", "").optBoolean("success"), "  removed again: refused");

        List<String> lines = audit();
        check(lines.stream().anyMatch(l -> l.startsWith("FTP_USER_ADDED|site=one.example.net user=designer folder=/shop/images success=true|admin|198.51.100.9")), "the audit log: who, what, from where");
        check(Set.of("FTP_USER_CHANGED", "FTP_USER_OFF", "FTP_USER_ON", "FTP_USER_PASSWORD", "FTP_USER_REMOVED").stream().allMatch(a -> lines.stream().anyMatch(l -> l.startsWith(a + "|"))), "  each change with its line");
        check(lines.stream().noneMatch(l -> l.contains(password) || l.contains(p.getString("password"))), "  no password in any line");

        System.out.println("\n== A list that cannot be read is never an empty one ==");
        SiteFtp.add(user("two.example.net", "writer").put("folder", "").put("addresses", new JSONArray()), "admin", "");
        String good = Files.readString(FtpUsers.state);
        Files.writeString(FtpUsers.state, good.substring(0, good.length() / 2));
        check(SiteFtp.state("").optBoolean("notRead") && SiteFtp.state("").optBoolean("notRead"), "half a file: the page says it cannot be read, every time it is asked");
        check(!SiteFtp.add(user("one.example.net", "third").put("folder", "").put("addresses", new JSONArray()), "admin", "").optBoolean("success")
                && Files.readString(FtpUsers.state).equals(good.substring(0, good.length() / 2)), "  nothing written over it");
        JSONObject anew = SiteFtp.startAgain("admin", "");
        java.util.List<String> aside;
        try (var l = Files.list(FtpUsers.state.getParent())) {
            aside = l.map(x -> x.getFileName().toString()).filter(x -> x.startsWith(FtpUsers.state.getFileName() + ".unreadable-")).toList();
        }
        check(anew.optBoolean("success") && anew.optJSONArray("users") != null && anew.getJSONArray("users").isEmpty(), "an administrator starts again: no user, and it can be read");
        check(aside.size() == 1 && Files.readString(FtpUsers.state.resolveSibling(aside.get(0))).equals(good.substring(0, good.length() / 2)) && anew.optString("message").contains(aside.get(0)),
                "  the damaged list kept, and the page says where");
        check(!SiteFtp.startAgain("admin", "").optBoolean("success") && Files.isRegularFile(FtpUsers.state), "  a list that can be read is never put aside");
        for (String bad : new String[] {"", "[]", "{}", "{\"key\": \"x\", \"users\": []}", good + "x", good.replace("\"users\"", "\"others\"")}) {
            Files.writeString(FtpUsers.state, bad);
            check(SiteFtp.state("").optBoolean("notRead"), "  a file that is not the list (" + bad.length() + " characters): not read, never empty");
        }
        Files.writeString(FtpUsers.state, good);

        System.out.println("\n== The server's settings, checked before anything is done ==");
        JSONObject on = new JSONObject().put("kind", "own").put("name", "").put("passive", "");
        check(!SiteFtp.turnOn(new JSONObject(on.toString()).put("kind", "other"), "admin", "").optBoolean("success"), "a certificate that is neither: refused");
        check(!SiteFtp.turnOn(new JSONObject(on.toString()).put("kind", "acme"), "admin", "").optBoolean("success"), "Let's Encrypt without a name: refused");
        check(SiteFtp.serverName("ftp.example.net") && SiteFtp.serverName("ftp.xn--p1ai") && !SiteFtp.serverName("ftp") && !SiteFtp.serverName("198.51.100.7")
                && !SiteFtp.serverName("ftp.example.7") && !SiteFtp.serverName("f".repeat(60) + ".example.net"), "a name of the public DNS, not an address nor a word");
        for (String bad : List.of("one.example.net", "-ftp.example.net", "ftp", "ftp.example.net; id", "FTP.example.net\n", "../x"))
            check(!SiteFtp.turnOn(new JSONObject(on.toString()).put("kind", "acme").put("name", bad), "admin", "").optBoolean("success"), "the name \"" + bad.strip() + "\": refused");
        for (String bad : List.of("10.0.0.1", "127.0.0.1", "2001:db8::1", "x", "1.2.3.4; id"))
            check(!SiteFtp.turnOn(new JSONObject(on.toString()).put("passive", bad), "admin", "").optBoolean("success"), "the public address \"" + bad + "\": refused");
        check(SiteFtp.jobs.isEmpty() && !FtpServer.on(), "  no work started");

        System.out.println("\n== A site deleted ==");
        SiteFtp.add(user("one.example.net", "third").put("folder", "").put("addresses", new JSONArray()), "admin", "");
        check(FtpServer.forget("two.example.net", l -> { }).isEmpty() && FtpUsers.read().users().stream().map(FtpUsers.User::name).toList().equals(List.of("third")), "its FTP users go with it, the other site's stay");

        System.out.println("\n== What the server is made of ==");
        FtpJail.conf = usual;
        String conf = FtpJail.serverConf(null);
        for (String l : List.of("TLS 3", "ExtAuth /var/sign-in/socket", "NoAnonymous yes", "ChrootEveryone yes", "MinUID 1000", "MaxDiskUsage 95", "Umask 137:027", "NoChmod yes", "AllowUserFXP no"))
            check(conf.contains("\n" + l + "\n"), "pure-ftpd: " + l);
        check(!conf.contains("ForcePassiveIP") && FtpJail.serverConf("198.51.100.7").contains("\nForcePassiveIP 198.51.100.7\n"), "  the public address only when there is one");
        check(FtpJail.texts(null, 990).get("etc/syslog.conf").startsWith("ftp.notice\t"), "its log: who enters and what goes wrong, not every connection, which would fill the disk");
        String fstab = FtpJail.fstab(List.of("two.example.net", "one.example.net"));
        check(fstab.contains("sites/one.example.net/public_html " + FtpJail.siteMount("one.example.net") + " nullfs rw,nosuid,noexec,nosymfollow 0 0"), "a site in the jail: its public_html, nothing run from it");
        check(fstab.lines().filter(l -> l.contains(" nullfs ro,")).count() == 2, "  the programs and the sign-in's socket: read-only");
        check(FtpJail.jailConf().contains("children.max = 0;") && !FtpJail.jailConf().contains("allow."), "the jail: nothing allowed beyond the usual, no jail in it");
        Path rc = Files.writeString(base.resolve("rc"), FtpJail.rcScript("/usr/local/openjdk25/bin/java", "/usr/local/daemoxcp-web/daemoxcp-web.jar"));
        check(org.daemoxcp.web.util.Shell.run(java.time.Duration.ofSeconds(20), "/bin/sh", "-n", rc.toString()).success(), "its rc.d script: sh reads it whole");
        String start = FtpJail.rcScript("java", "jar");
        start = start.substring(start.indexOf("ftp_start()\n"));
        check(start.indexOf("rm -rf \"$run/jail\"") > start.indexOf("ftp_unmount") && start.indexOf("rm -rf \"$run/jail\"") < start.indexOf("\"$run/jail/pure-ftpd\""),
                "  what the jail wrote in its own folder goes before root makes it again: no link of its is followed");
        // Until 30/12/2026 its lists kept the hours of the zone the server had when FTP was turned on, after a restart of the machine too.
        check(start.indexOf("/usr/bin/install -m 644 -o root -g wheel /etc/localtime \"$tree/etc/localtime\"") < start.indexOf("/usr/sbin/jail -q -f") && start.contains("/bin/rm -f \"$tree/etc/localtime\"")
                && FtpJail.rcScript("java", "jar").contains("tree='" + FtpJail.tree() + "'"), "  the server's time zone, taken at each start");
        java.nio.file.Path pem = base.resolve("ftp.pem");
        FtpJail.conf = base;
        Files.writeString(pem, FtpCertificate.own("ftp.example.net", "198.51.100.7", l -> { }));
        FtpJail.conf = usual;
        FtpCertificate.InUse cert = FtpCertificate.inUse(pem);
        check(cert != null && cert.ownMade() && cert.daysLeft() > 3600 && cert.fingerprint().matches("([0-9a-f]{2}:){31}[0-9a-f]{2}"), "the certificate read from the file that begins with its key");
        check(cert != null && cert.fits(new FtpServer.State(true, "ftp.example.net", FtpServer.Certificate.OWN, "")) && !cert.fits(new FtpServer.State(true, "other.example.net", FtpServer.Certificate.OWN, ""))
                && !cert.fits(new FtpServer.State(true, "ftp.example.net", FtpServer.Certificate.ACME, "")), "  kept for its name and its kind, made again for another");
        FtpServer.State named = new FtpServer.State(true, "ftp.example.net", FtpServer.Certificate.ACME, "");
        java.util.function.LongFunction<FtpCertificate.InUse> left = d -> new FtpCertificate.InUse(java.time.Instant.now().plus(d, java.time.temporal.ChronoUnit.DAYS), d, List.of("ftp.example.net"), false, "");
        check(!FtpServer.renewNow(left.apply(31), named, () -> false) && FtpServer.renewNow(left.apply(30), named, () -> false), "renewed with 30 days left, not before");
        check(!FtpServer.renewNow(left.apply(30), named, () -> true) && !FtpServer.renewNow(left.apply(8), named, () -> true) && FtpServer.renewNow(left.apply(7), named, () -> true),
                "  with somebody connected it waits for another day, until 7 are left");
        check(FtpServer.renewNow(null, named, () -> true) && FtpServer.renewNow(left.apply(80), new FtpServer.State(true, "other.example.net", FtpServer.Certificate.ACME, ""), () -> true), "  none, or for another name: at once");
        check(FtpJail.inside("/usr/local/lib/libsodium.so.26").equals("usr/lib/libsodium.so.26") && FtpJail.inside("/lib/libc.so.7").equals("lib/libc.so.7")
                && FtpJail.inside(FtpJail.SERVER).equals("usr/local/sbin/pure-ftpd"), "  a package's library where the jail's loader looks, the rest in its place");
        check(!Files.readString(rc).matches("(?s).*@[A-Z]+@.*"), "  no mark left to fill in");

        System.out.println(failures == 0 ? "\nALL CHECKS PASSED" : "\n" + failures + " CHECKS FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    /** A site's user as SiteUser writes it: its GECOS names the site. */
    static String line(String site, int uid) {
        return "site_w" + uid + ":*:" + uid + ":" + uid + ":" + SiteUser.COMMENT + site + ":" + SiteUser.sites.resolve(site) + ":/usr/sbin/nologin\n";
    }
}
