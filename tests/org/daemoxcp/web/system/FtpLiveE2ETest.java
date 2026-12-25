package org.daemoxcp.web.system;

import org.daemoxcp.web.Main;
import org.daemoxcp.web.db.DatabaseManager;
import org.daemoxcp.web.i18n.Translated;
import org.daemoxcp.web.util.Shell;
import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * The sites' FTP server for real, on the VM only: the package installed, its jail started, and curl as the FTP program
 * of whoever works on a site. Two sites of the server with their own user are named on the command line; what is made in
 * their public_html is in a folder of the test's own, removed at the end, and the server is turned off again.
 *
 * Run as root on the VM, from the panel's folder's copy (an empty folder with "database/"), the jar in its place:
 *   java -cp tests:daemoxcp-web.jar org.daemoxcp.web.system.FtpLiveE2ETest site-one site-two
 */
public class FtpLiveE2ETest {

    static int failures = 0;
    static final String MARK = "ftp-live-test";

    static void check(boolean ok, String what) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failures++;
    }

    /** curl with the given arguments; what it wrote with its exit code first: "0|...". */
    static String curl(String user, String... more) {
        List<String> c = new ArrayList<>(List.of("/usr/local/bin/curl", "-sS", "-k", "--max-time", "60", "--ssl-reqd"));
        if (user != null) c.addAll(List.of("-u", user));
        c.addAll(List.of(more));
        Shell.Result r = Shell.run(Duration.ofSeconds(90), c.toArray(new String[0]));
        return r.exitCode() + "|" + r.output();
    }

    static String sh(String command) {
        return Shell.runShell(Duration.ofSeconds(60), command).outputTrim();
    }

    static JSONObject user(String site, String name, String folder, String... addresses) {
        JSONArray a = new JSONArray();
        for (String s : addresses) a.put(new JSONObject().put("address", s).put("label", ""));
        return new JSONObject().put("domain", site).put("name", name).put("folder", folder).put("addresses", a);
    }

    public static void main(String[] args) throws Exception {
        if (!"root".equals(System.getProperty("user.name")) || !Files.isExecutable(Path.of("/usr/local/bin/curl"))) {
            System.out.println("needs root on the test machine, with curl");
            System.exit(2);
        }
        List<String> with = args.length == 2 ? List.of(args) : VirtualHost.inventory().stream().filter(x -> SiteUser.siteUserOf(x).isPresent()).sorted().limit(2).toList();
        if (with.size() < 2) {
            System.out.println("needs two sites with a user of their own");
            System.exit(2);
        }
        // The program that says who enters is started from this jar, as its own user.
        if (RcService.jarPath().isEmpty()) {
            System.out.println("needs the panel's jar, not its classes in a folder");
            System.exit(2);
        }
        Path jar = Path.of(RcService.jarPath());
        for (Path p = jar; p != null; p = p.getParent()) {
            if (Files.getPosixFilePermissions(p).contains(p.equals(jar) ? java.nio.file.attribute.PosixFilePermission.OTHERS_READ : java.nio.file.attribute.PosixFilePermission.OTHERS_EXECUTE)) continue;
            System.out.println("needs the panel's jar where every user can read it: " + p);
            System.exit(2);
        }
        String one = with.get(0), two = with.get(1), url = "ftp://127.0.0.1/";
        org.daemoxcp.web.i18n.I18n.setCurrent("en");
        Main.dbManager = new DatabaseManager();
        if (Main.dbManager.check_tables() < 2) { Main.dbManager.create_tables(); Main.dbManager.insert_data_default(); }
        try (var st = Main.dbManager.get_connection().createStatement()) {
            st.executeUpdate("CREATE TABLE IF NOT EXISTS audit_log (id INTEGER PRIMARY KEY AUTOINCREMENT, created_at DATETIME NOT NULL,"
                    + " actor TEXT, action TEXT NOT NULL, detail TEXT, ip TEXT)");
        }
        if (FtpServer.on() || !FtpUsers.read().users().isEmpty()) {
            System.out.println("the FTP server of this machine is in use: nothing done");
            System.exit(1);
        }
        SiteUser.User u1 = SiteUser.siteUserOf(one).orElseThrow(), u2 = SiteUser.siteUserOf(two).orElseThrow();
        Path beside = SiteUser.sites.resolve(two).resolve("public_html").resolve(MARK);
        Path folder = SiteUser.sites.resolve(one).resolve("public_html").resolve(MARK), work = Files.createTempDirectory(Path.of("/var/tmp"), "ftp-live-");
        try {
            System.out.println("== Turned on ==");
            long from = System.nanoTime();
            Translated why = FtpServer.turnOn(new FtpServer.State(true, "", FtpServer.Certificate.OWN, ""), l -> System.out.println("     | " + l));
            check(why == null, "turned on in " + (System.nanoTime() - from) / 1_000_000_000 + " s" + (why == null ? "" : ": " + why.english()));
            check(FtpServer.answers(), "it answers");
            if (why != null) throw new IllegalStateException("the server is not on: the rest cannot be tried");
            JSONObject st = FtpServer.status();
            System.out.println("     | " + st);
            check(st.optLong("daysLeft") > 3000 && st.optString("fingerprint").matches("([0-9a-f]{2}:){31}[0-9a-f]{2}"), "its own certificate, with its fingerprint");
            System.out.println(sh("ps -J " + FtpJail.NAME + " -o user,uid,comm,args; ps -U " + FtpSignIn.USER + " -o user,rss,comm"));
            String kept = st.optString("fingerprint");
            why = FtpServer.turnOn(new FtpServer.State(true, "", FtpServer.Certificate.OWN, ""), l -> { });
            check(why == null && FtpServer.answers() && FtpServer.status().optString("fingerprint").equals(kept), "turned on again: the same certificate, the FTP programs that know it are not alarmed");
            check(sh("pfctl -sr").contains("ftp_clients") && sh("pfctl -t ftp_clients -T show").isEmpty(), "pf: the rule is there, its table empty while no user is");

            System.out.println("\n== A user of the first site ==");
            Files.createDirectory(folder);
            Files.writeString(folder.resolve("index.txt"), "hello\n");
            sh("chown -R " + u1.uid() + ":$(stat -f %g " + folder.getParent() + ") " + folder);
            JSONObject made = SiteFtp.add(user(one, "live-one", MARK), "test", "");
            String login = "live-one:" + made.optString("password");
            check(made.optBoolean("success") && !made.has("warning"), "added " + made.optString("error") + made.optString("warning"));
            String list = curl(login, url);
            check(list.startsWith("0|") && list.contains("index.txt"), "its list, encrypted: " + list.strip());
            check(curl(login, url + "index.txt").equals("0|hello\n"), "a file read");
            byte[] big = new byte[20_000_000];
            new java.util.Random(7).nextBytes(big);
            Files.write(work.resolve("big.bin"), big);
            check(curl(login, "-T", work.resolve("big.bin").toString(), url).startsWith("0|"), "20 MB uploaded");
            check(java.util.Arrays.equals(Files.readAllBytes(folder.resolve("big.bin")), big), "  the same bytes on the disk");
            String owner = sh("stat -f '%u %g %Lp' " + folder.resolve("big.bin")), folderGroup = sh("stat -f %g " + folder);
            check(owner.equals(u1.uid() + " " + folderGroup + " 640"), "  the site's own, readable by its group, by nobody else: " + owner);
            curl(login, "--ftp-create-dirs", "-T", work.resolve("big.bin").toString(), url + "a/b/again.bin");
            check(sh("stat -f '%u %g %Lp' " + folder.resolve("a")).equals(u1.uid() + " " + folderGroup + " 750"), "  a folder made: " + sh("stat -f '%u %g %Lp' " + folder.resolve("a")));
            curl(login, url, "-Q", "SITE CHMOD 4777 index.txt");
            check(PosixFilePermissions.toString(Files.getPosixFilePermissions(folder.resolve("index.txt"))).endsWith("r--"), "its rights cannot be opened to everybody");

            System.out.println("\n== Refused ==");
            check(!curl("live-one:wrong", url).startsWith("0|"), "a wrong password");
            check(!curl("nobody-here:x", url).startsWith("0|"), "a name that is not there");
            check(!curl("anonymous:x@example.net", url).startsWith("0|"), "anonymous");
            check(!curl("root:x", url).startsWith("0|"), "root");
            Shell.Result plain = Shell.run(Duration.ofSeconds(30), "/usr/local/bin/curl", "-sS", "--max-time", "20", "-u", login, url);
            check(!plain.success(), "without encryption: " + plain.outputTrim());
            // The other site in the jail too, with a file everybody may read: only the server keeps this user out of it.
            Files.createDirectory(beside);
            Files.writeString(beside.resolve("open.txt"), "root: of the other site\n");
            sh("chown -R " + u2.uid() + " " + beside + "; chmod 755 " + beside + "; chmod 644 " + beside.resolve("open.txt"));
            SiteFtp.add(user(two, "live-three", ""), "test", "");
            check(sh("mount -p").contains(FtpJail.siteMount(two).toString()), "the other site is in the jail now");
            Files.writeString(folder.getParent().resolve(MARK + ".above"), "root: above\n");
            for (String[] l : new String[][] {{"passwd", "/etc/passwd"}, {"abs", FtpJail.SITES + "/" + two + "/" + MARK}, {"up", "../../" + two + "/" + MARK}, {"above", "../" + MARK + ".above"}, {"self", "index.txt"}})
                sh("ln -s " + l[1] + " " + folder.resolve(l[0]) + "; chown -h " + u1.uid() + " " + folder.resolve(l[0]));
            for (String p : new String[] {"passwd", "abs/open.txt", "up/open.txt", "above", "self"}) {
                String got = curl(login, url + p);
                check(!got.startsWith("0|") && !got.contains("root:") && !got.contains("hello"), "a link not followed: " + p + " (" + got.strip() + ")");
            }
            for (String p : new String[] {"../" + MARK + ".above", "../../" + two + "/" + MARK + "/open.txt", "/" + FtpJail.SITES + "/" + two + "/" + MARK + "/open.txt", "/etc/passwd", "a/../../" + MARK + ".above"}) {
                String got = curl(login, "--path-as-is", url + p);
                check(!got.contains("root:"), "a path that leads outside: " + p + " (" + got.strip() + ")");
            }
            for (String way : new String[] {"singlecwd", "multicwd", "nocwd"})
                check(!curl(login, "--path-as-is", "--ftp-method", way, url + "%2e%2e/" + MARK + ".above").contains("root:"), "  nor asked in another way: " + way);
            curl(login, url, "-Q", "RNFR index.txt", "-Q", "RNTO ../" + MARK + ".moved");
            curl(login, url, "-Q", "RNFR index.txt", "-Q", "RNTO abs/" + MARK + ".moved");
            curl(login, "-T", work.resolve("big.bin").toString(), url + "above");
            curl(login, "-T", work.resolve("big.bin").toString(), url + "abs/written.bin");
            check(!Files.exists(folder.getParent().resolve(MARK + ".moved")) && !Files.exists(beside.resolve(MARK + ".moved")) && !Files.exists(beside.resolve("written.bin"))
                    && Files.readString(folder.getParent().resolve(MARK + ".above")).equals("root: above\n"), "nothing moved or written outside");
            check(Files.readString(folder.resolve(MARK + ".moved")).equals("hello\n"), "  \"..\" from the top of its folder is its folder: the file was renamed there");
            SiteFtp.remove(new JSONObject().put("domain", two).put("name", "live-three"), "test", "");

            System.out.println("\n== Another user, only from an address ==");
            JSONObject second = SiteFtp.add(user(two, "live-two", "", "198.51.100.9"), "test", "");
            check(second.optBoolean("success") && !curl("live-two:" + second.optString("password"), url).startsWith("0|"), "the right password from another address: refused");
            check(sh("pfctl -t ftp_clients -T show | wc -l").trim().equals("2"), "pf: everybody, because the first user may enter from anywhere");
            SiteFtp.change(user(one, "live-one", MARK, "127.0.0.1", "203.0.113.0/24"), "test", "");
            String table = sh("pfctl -t ftp_clients -T show");
            check(table.contains("198.51.100.9") && table.contains("203.0.113.0/24") && !table.contains("0.0.0.0"), "  with addresses for both: only those: " + table.replaceAll("\\s+", " "));
            check(curl(login, url).startsWith("0|"), "  the first from its address: in");

            System.out.println("\n== Whoever is in goes out ==");
            Process long1 = new ProcessBuilder("/usr/local/bin/curl", "-sS", "-k", "--ssl-reqd", "--limit-rate", "100k", "-u", login, "-o", "/dev/null", url + "big.bin").redirectErrorStream(true).start();
            Thread.sleep(4000);
            String in = sh("ps -J " + FtpJail.NAME + " -o uid= -o comm=");
            check(java.util.Arrays.stream(in.split("\n")).anyMatch(l -> l.trim().startsWith(u1.uid() + " ")), "connected as the site's own user: " + in.replaceAll("\\s+", " "));
            check(SiteFtp.change(new JSONObject().put("domain", one).put("name", "live-one").put("on", false), "test", "").optBoolean("success"), "the user stopped");
            check(long1.waitFor(10, java.util.concurrent.TimeUnit.SECONDS) && long1.exitValue() != 0, "  its download cut");
            check(!curl(login, url).startsWith("0|"), "  and no way back in");
            check(!sh("mount -p").contains(FtpJail.siteMount(one).toString()), "  its site out of the jail");
            SiteFtp.change(new JSONObject().put("domain", one).put("name", "live-one").put("on", true), "test", "");
            check(curl(login, url).startsWith("0|"), "let in again: in");
            JSONObject fresh = SiteFtp.password(new JSONObject().put("domain", one).put("name", "live-one"), "test", "");
            check(!curl(login, url).startsWith("0|") && curl("live-one:" + fresh.optString("password"), url).startsWith("0|"), "a new password: the old one refused, the new one good");

            System.out.println("\n== What the jail holds ==");
            String jid = sh("jls -j " + FtpJail.NAME + " jid");
            check(!sh("find " + FtpJail.tree() + " -type f -perm -111 | grep -v '\\.so' ").contains("/bin/sh"), "no shell in it: " + sh("find " + FtpJail.tree() + " -type f -perm -111 | grep -v '\\.so'").replaceAll("\\s+", " "));
            check(sh("jexec " + jid + " /bin/ls 2>&1").contains("No such file"), "  and nothing to look around with");
            System.out.println("     | " + sh("du -sh " + FtpJail.tree()));
            sh("service " + FtpJail.NAME + " restart");
            check(FtpServer.answers() && curl("live-one:" + fresh.optString("password"), url).startsWith("0|"), "started again by its service alone: it works");
            FtpServer.ensureAtBoot();
            check(FtpServer.answers(), "the panel's start finds it in order");

            System.out.println("\n== Put right by itself ==");
            Path html = SiteUser.sites.resolve(two).resolve("public_html"), aside = html.resolveSibling("public_html." + MARK);
            JSONObject four = SiteFtp.add(user(two, "live-four", ""), "test", "");
            String as4 = "live-four:" + four.optString("password");
            check(curl(as4, url).startsWith("0|"), "a user of the other site: in");
            sh("mv " + html + " " + aside + " && cp -Rp " + aside + " " + html + " && echo new > " + html + "/" + MARK + ".new && chown " + u2.uid() + " " + html + "/" + MARK + ".new");
            check(!curl(as4, url).contains(MARK + ".new"), "its public_html replaced by hand, from a copy: the jail still has the one of before");
            FtpServer.everyDay();
            check(curl(as4, url).contains(MARK + ".new"), "  the daily round: the folder of now");
            sh("umount " + FtpJail.siteMount(two) + "; rm -rf " + html + " && mv " + aside + " " + html);
            FtpServer.everyDay();
            check(curl(as4, url).startsWith("0|") && !Files.exists(aside), "  and back");
            SiteFtp.remove(new JSONObject().put("domain", two).put("name", "live-four"), "test", "");
            Path inJail = FtpJail.tree().resolve(FtpJail.inside(FtpJail.SERVER));
            String was = sh("sha256 -q " + inJail), pid = sh("pgrep -o pure-ftpd");
            // Another file in its place: the one that runs cannot be written.
            sh("cp -p " + inJail + " " + inJail + ".x && printf x >> " + inJail + ".x && mv -f " + inJail + ".x " + inJail);
            check(!sh("sha256 -q " + inJail).equals(was), "(another program planted in the jail)");
            FtpServer.everyDay();
            check(sh("sha256 -q " + inJail).equals(was) && !sh("pgrep -o pure-ftpd").equals(pid) && FtpServer.answers(), "a program in the jail that is not the server's of now, as after an update: copied again, started again");
            String same = sh("pgrep -o pure-ftpd");
            FtpServer.everyDay();
            check(sh("pgrep -o pure-ftpd").equals(same), "  nothing to do: not touched");
            System.out.println(sh("tail -5 " + FtpJail.logs.resolve("sign-in.log") + "; tail -5 " + FtpJail.logs.resolve("jail/ftp.log")));

            System.out.println("\n== The daily round and the page at the same moment ==");
            SiteFtp.add(user(one, "live-five", ""), "test", "");
            Thread round = Thread.ofPlatform().start(() -> {
                for (int i = 0; i < 40; i++) {
                    FtpServer.everyDay();
                    // A lock of Java's is not given in turn: without a pause the page would hardly ever get it.
                    java.util.concurrent.locks.LockSupport.parkNanos(60_000_000L);
                }
            });
            int asked = 0, undone = 0;
            boolean on = true;
            while (round.isAlive()) {
                on = !on;
                SiteFtp.change(new JSONObject().put("domain", one).put("name", "live-five").put("on", on), "test", "");
                asked++;
                Thread.sleep(java.util.concurrent.ThreadLocalRandom.current().nextInt(40, 400));
                boolean now = on;
                if (FtpUsers.read().users().stream().noneMatch(u -> u.name().equals("live-five") && u.on() == now)) undone++;
            }
            check(asked > 10 && undone == 0, "a user stopped and let in " + asked + " times during 40 rounds: undone " + undone + " times");
            SiteFtp.remove(new JSONObject().put("domain", one).put("name", "live-five"), "test", "");

            System.out.println("\n== Its certificate near its end ==");
            sh("cd " + work + " && openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -days 20 -subj /CN=FTP -keyout k.pem -out c.pem 2>/dev/null; cat k.pem c.pem > " + FtpServer.pemFile() + "; rm k.pem c.pem");
            String near = FtpCertificate.inUse(FtpServer.pemFile()).fingerprint(), again = "live-one:" + fresh.optString("password");
            FtpServer.ensureAtBoot();   // into the jail, where it would have been for months
            check(FtpServer.status().optLong("daysLeft") < 21, "20 days left");
            Process busy = new ProcessBuilder("/usr/local/bin/curl", "-sS", "-k", "--ssl-reqd", "--limit-rate", "2000k", "-u", again, "-o", "/dev/null", url + "big.bin").redirectErrorStream(true).start();
            Thread.sleep(3000);
            FtpServer.everyDay();
            check(busy.isAlive() && FtpCertificate.inUse(FtpServer.pemFile()).fingerprint().equals(near), "somebody is downloading: it waits for another day");
            check(busy.waitFor(60, java.util.concurrent.TimeUnit.SECONDS) && busy.exitValue() == 0, "  the download finishes, whole");
            FtpServer.everyDay();
            FtpCertificate.InUse then = FtpCertificate.inUse(FtpServer.pemFile());
            check(!then.fingerprint().equals(near) && then.daysLeft() > 3000 && curl(again, url).startsWith("0|"), "nobody connected: renewed, and in with the new one");

            System.out.println("\n== fail2ban ==");
            if (!sh("fail2ban-client ping").contains("pong")) {
                System.out.println("  NOT TRIED: fail2ban does not run here");
            } else {
                String far = "198.51.100.77", inside = "fail2ban-client get " + FtpGuard.JAIL + " banip";
                check(sh("fail2ban-client status").contains(FtpGuard.JAIL), "it reads the sign-in's log");
                Path log = FtpJail.logs.resolve("sign-in.log");
                for (int i = 0; i < 12; i++) Files.writeString(log, java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS) + " refused: nobody, wrong password from " + far + "\n", java.nio.file.StandardOpenOption.APPEND);
                for (int i = 0; i < 30 && !sh(inside).contains(far); i++) Thread.sleep(500);
                check(sh(inside).contains(far), "ten refusals from one address: banned");
                String rules = sh("pfctl -a f2b/" + FtpGuard.JAIL + " -sr"), held = sh("pfctl -a f2b/" + FtpGuard.JAIL + " -t f2b-" + FtpGuard.JAIL + " -T show");
                check(rules.contains("port = ftp") && rules.contains("2100:2199") && held.contains(far), "  pf closes the FTP ports to it: " + rules.replaceAll("\\s+", " "));
                sh("fail2ban-client set " + FtpGuard.JAIL + " unbanip " + far);
                check(!sh(inside).contains(far), "  and lets it back in");
                sh("sed -i '' '/ from " + far + "$/d' " + log);
            }

            System.out.println("\n== Every place taken ==");
            List<java.net.Socket> places = new ArrayList<>();
            for (int i = 0; i < 12; i++) places.add(new java.net.Socket("127.0.0.1", FtpJail.PORT));
            Thread.sleep(1500);
            String full = curl(again, url), before = sh("pgrep -o pure-ftpd");
            check(!full.startsWith("0|") && FtpServer.answers(), "no place left from here (" + full.strip() + "): it answers all the same");
            FtpServer.everyDay();
            check(sh("pgrep -o pure-ftpd").equals(before), "  the daily round does not start it again, which would cut off who is in");
            for (java.net.Socket s : places) s.close();
            String reach = "/usr/bin/su -m " + u2.name() + " -c '/usr/bin/nc -z -w 3 127.0.0.1 ";
            if (sh("pfctl -s info").contains("Status: Enabled"))
                check(!sh(reach + "21' && echo in").contains("in") && sh(reach + "443' && echo in").contains("in"), "a site's program does not reach it from this machine, and takes no place; the web it does");
            else System.out.println("  NOT TRIED: pf is off here");

            System.out.println("\n== What the jail could leave behind ==");
            Path trap = Files.createDirectory(work.resolve("trap")), planted = FtpJail.run.resolve("jail/pure-ftpd");
            Files.setPosixFilePermissions(trap, PosixFilePermissions.fromString("rwx------"));
            sh("service " + FtpJail.NAME + " onestop; rm -rf " + planted + "; ln -s " + trap + " " + planted + "; chown nobody " + trap + "; service " + FtpJail.NAME + " onestart");
            check(sh("stat -f '%Su %Lp' " + trap).equals("nobody 700") && Files.isDirectory(planted, LinkOption.NOFOLLOW_LINKS) && FtpServer.answers(),
                    "a link in its own folder, to a folder of the server's: not followed at the next start (" + sh("stat -f '%Su %Lp' " + trap) + ")");
            String other = FtpCertificate.own("", "", l -> { });
            Files.writeString(FtpServer.pemFile(), other);
            String served = "openssl s_client -connect 127.0.0.1:21 -starttls ftp </dev/null 2>/dev/null | openssl x509 -noout -fingerprint -sha256 | cut -d= -f2 | tr A-F a-f";
            String unlike = sh(served);
            FtpServer.ensureAtBoot();
            check(!unlike.equals(FtpCertificate.inUse(FtpServer.pemFile()).fingerprint()) && sh(served).equals(FtpCertificate.inUse(FtpServer.pemFile()).fingerprint()),
                    "a certificate written, but not in the jail yet, as after a stop halfway: put there at the start");

            System.out.println("\n== Two users of one site ==");
            JSONObject six = SiteFtp.add(user(one, "live-six", MARK), "test", "");
            SiteFtp.change(new JSONObject().put("domain", one).put("name", "live-six").put("on", false), "test", "");
            Process after = new ProcessBuilder("/usr/local/bin/curl", "-sS", "-k", "--ssl-reqd", "--limit-rate", "2000k", "-u", again, "-o", "/dev/null", url + "big.bin").redirectErrorStream(true).start();
            check(after.waitFor(60, java.util.concurrent.TimeUnit.SECONDS) && after.exitValue() == 0, "one stopped, the other in just after: the second look a moment later does not cut it off");

            // A connection there at the change, that signs in between the first look and the second.
            SiteFtp.change(new JSONObject().put("domain", one).put("name", "live-six").put("on", true), "test", "");
            Path talk = work.resolve("talk");
            Process slow = new ProcessBuilder("/bin/sh", "-c", "(sleep 3; printf 'USER live-one\\r\\nPASS %s\\r\\n' \"$1\"; sleep 20) | openssl s_client -quiet -connect 127.0.0.1:21 -starttls ftp > " + talk + " 2>&1", "sh", fresh.optString("password")).start();
            Thread.sleep(1200);
            SiteFtp.change(new JSONObject().put("domain", one).put("name", "live-six").put("on", false), "test", "");
            Thread.sleep(6000);
            check(Files.readString(talk).contains("230 ") && !FtpServer.somebodyIn(), "a sign-in under way at the change: it had its yes, and the second look closed it");
            slow.descendants().forEach(ProcessHandle::destroy);
            slow.destroy();

            System.out.println("\n== The disk full while somebody must go ==");
            Path kept1 = FtpUsers.state, shut = Files.createDirectory(work.resolve("shut"));
            FtpUsers.state = Files.copy(kept1, shut.resolve("ftp-users.json"));
            sh("chflags schg " + shut);   // nothing can be written there, not even by root
            try {
                Process in2 = new ProcessBuilder("/usr/local/bin/curl", "-sS", "-k", "--ssl-reqd", "--limit-rate", "100k", "-u", again, "-o", "/dev/null", url + "big.bin").redirectErrorStream(true).start();
                Thread.sleep(3000);
                JSONObject not = SiteFtp.change(new JSONObject().put("domain", one).put("name", "live-one").put("on", false), "test", "");
                check(!not.optBoolean("success") && in2.waitFor(10, java.util.concurrent.TimeUnit.SECONDS) && in2.exitValue() != 0, "not saved, and the page says so; whoever was in is out: " + not.optString("error"));
                check(!curl(again, url).contains("big.bin") && !sh("mount -p").contains(FtpJail.siteMount(one).toString()), "  the site's files are not in the jail any more");
            } finally {
                sh("chflags noschg " + shut);
                FtpUsers.state = kept1;
            }
            FtpServer.everyDay();
            check(curl(again, url).contains("big.bin"), "  room again: the daily round puts it back as it was written");

            System.out.println("\n== A turning off and a turning on that stop halfway ==");
            Path state = FtpServer.state;
            Path on1 = Files.createDirectory(work.resolve("shut-on")), off1 = Files.createDirectory(work.resolve("shut-off"));
            String was1 = Files.readString(state), asOff = was1.replaceFirst("\"on\"\\s*:\\s*true", "\"on\": false");
            FtpServer.state = Files.writeString(on1.resolve("ftp.json"), was1);
            Files.writeString(off1.resolve("ftp.json"), asOff);
            sh("chflags schg " + on1 + " " + off1);
            Translated off = FtpServer.turnOff(l -> { });
            check(off != null && !FtpServer.jailRuns(), "turned off, the state not written: it is stopped all the same");
            FtpServer.state = off1.resolve("ftp.json");
            Translated no = FtpServer.turnOn(new FtpServer.State(true, "", FtpServer.Certificate.OWN, ""), l -> { });
            check(no != null && !FtpServer.jailRuns() && !Files.exists(FtpServer.rcScript) && sh("sysrc -n " + FtpJail.NAME + "_enable 2>&1").contains("unknown"), "turned on from off, the state not written: nothing left running, nor at the server's start");
            sh("chflags noschg " + on1 + " " + off1);
            FtpServer.state = state;
            FtpServer.everyDay();
            check(FtpServer.answers() && curl(again, url).startsWith("0|"), "  written as on all the time: the daily round starts it");
            Files.writeString(state, asOff);
            check(!FtpServer.on() && FtpServer.status().optBoolean("stillRuns"), "written as off, but running: the page is told");
            FtpServer.everyDay();
            check(!FtpServer.jailRuns() && !FtpServer.status().optBoolean("stillRuns"), "  the daily round stops it");
            check(FtpServer.turnOn(FtpServer.read(), l -> { }) == null && curl(again, url).startsWith("0|"), "  turned on again: in");

            System.out.println("\n== The site deleted ==");
            check(FtpServer.forget(two, l -> System.out.println("     | " + l)).isEmpty() && FtpUsers.read().users().size() == 2, "its user gone, the other's stay");
        } finally {
            sh("chflags -R noschg " + work);
            System.out.println("\n== Turned off ==");
            FtpServer.forget(one, l -> { });
            Translated why = FtpServer.turnOff(l -> System.out.println("     | " + l));
            check(why == null, "turned off" + (why == null ? "" : ": " + why.english()));
            check(sh("mount -p").lines().noneMatch(l -> l.contains(FtpJail.base.toString())), "no mount left");
            check(sh("pfctl -sr").lines().noneMatch(l -> l.contains("ftp_clients")), "pf: its ports closed");
            check(sh("ps -axo user= | grep -c " + FtpSignIn.USER).equals("0"), "no program of its left");
            for (Path p : List.of(folder, beside)) if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) SiteMaking.removeTree(p);
            for (String s : List.of(".above", ".moved")) Files.deleteIfExists(folder.getParent().resolve(MARK + s));
            SiteMaking.removeTree(work);
        }
        System.out.println(failures == 0 ? "\nALL CHECKS PASSED" : "\n" + failures + " CHECKS FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}
