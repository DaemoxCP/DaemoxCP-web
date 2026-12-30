package org.daemoxcp.web.system;

import org.json.JSONObject;

import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

/**
 * The banned addresses refused by the sites too (SiteBans, 29/12/2026), with a folder and an nginx of the test's own: who
 * is in nginx's file, when it is written, what happens when nginx refuses it, the choice to leave the sites out, and what
 * somebody writes in the file by hand.
 *
 * java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.SiteBansTest
 */
public class SiteBansTest {

    static int failed = 0, done = 0;
    static final PrintStream OUT = System.out;

    static void check(String what, boolean ok) {
        done++;
        OUT.println((ok ? "  OK   " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static final List<String> ASKED = new ArrayList<>();
    static String nginxSays = null;

    static VirtualHost.Outcome said(boolean ok, String output) {
        return new VirtualHost.Outcome(ok, output);
    }

    static List<String> denied() throws Exception {
        return Files.readAllLines(SiteBans.file()).stream().filter(l -> !l.startsWith("#")).toList();
    }

    static String refusal(boolean wanted) throws Exception {
        try {
            SiteBans.set(wanted);
            return null;
        } catch (LoginGuard.Refused e) {
            return e.key + e.values;
        }
    }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("site-bans");
        SiteBans.dir = dir.resolve("daemoxcp-http.d");
        HttpRedirect.nginxConf = dir.resolve("nginx.conf");
        BannedAddresses.file = dir.resolve("banned-addresses");
        AddressBans.file = dir.resolve("banned-by-hand.list");
        AddressBans.clock = () -> Instant.parse("2026-12-29T10:00:00Z");
        AddressBans.pf = rules -> null;
        AddressBans.held = () -> null;
        AddressBans.pfctl = arguments -> "";
        Fail2ban.jailLocal = dir.resolve("jail.local");
        LoginGuard.sshPorts = () -> new TreeSet<>(List.of(22));
        LoginGuard.installed = () -> false;
        VirtualHost.nginx = new VirtualHost.Nginx() {
            @Override public VirtualHost.Outcome probe() { ASKED.add("test"); return said(nginxSays == null, nginxSays == null ? "" : nginxSays); }
            @Override public VirtualHost.Outcome reload() { ASKED.add("reload"); return said(true, ""); }
        };

        OUT.println("\n== Without nginx ==");
        check("nothing is written, nothing asked", SiteBans.apply() == null && ASKED.isEmpty() && !Files.exists(SiteBans.dir));
        check("the page knows", !SiteBans.status().getBoolean("nginx") && "sitesNoNginx{}".equals(refusal(true)));

        OUT.println("\n== Nobody banned ==");
        Files.createDirectories(SiteBans.dir);
        Files.writeString(HttpRedirect.nginxConf, "http {\n    " + HttpRedirect.INCLUDE + "\n}\n");
        SiteBans.follow();
        check("a test, or the terminal's menu, never writes the server's file by following the bans", !Files.exists(SiteBans.file()));
        SiteBans.started = true;
        SiteBans.follow();
        check("the file is there, only root's, and refuses nobody", denied().isEmpty()
                && PosixFilePermissions.toString(Files.getPosixFilePermissions(SiteBans.file())).equals("rw-------"));
        check("it says who writes it, why, and how to leave the sites out", Files.readString(SiteBans.file()).contains(Product.WRITTEN)
                && Files.readString(SiteBans.file()).contains("Cloudflare") && Files.readString(SiteBans.file()).contains("# off"));
        check("that sentence is not the choice itself", SiteBans.on(Files.readString(SiteBans.file())));
        ASKED.clear();
        SiteBans.follow();
        check("the same again: nginx is not asked", ASKED.isEmpty());

        OUT.println("\n== Bans ==");
        Files.writeString(BannedAddresses.file, "198.51.100.66\n2001:db8:7:8:1::5\n");
        SiteBans.follow();
        check("fail2ban's: an IPv4 address alone, an IPv6 one with its /64", denied().equals(List.of("deny 198.51.100.66;", "deny 2001:db8:7:8:0:0:0:0/64;")));
        check("checked, then read by nginx", ASKED.equals(List.of("test", "reload")));
        AddressBans.add("203.0.113.0/24", 3600, "");
        check("one by hand, a network: at once", denied().contains("deny 203.0.113.0/24;") && denied().size() == 3);
        AddressBans.add("198.51.100.66", 3600, "");
        check("the same address from both: one line", denied().size() == 3);
        AddressBans.remove("203.0.113.0/24");
        check("its end: at once too", !denied().contains("deny 203.0.113.0/24;"));
        AddressBans.remove("198.51.100.66");
        check("fail2ban's stays when the one by hand ends", denied().contains("deny 198.51.100.66;"));
        Files.writeString(BannedAddresses.file, "198.51.100.66\n; } evil {\n0.0.0.0/0;\n");
        SiteBans.follow();
        check("only addresses reach nginx's file, whatever the list holds", denied().equals(List.of("deny 198.51.100.66;")));

        OUT.println("\n== nginx refuses its files ==");
        nginxSays = "nginx: [emerg] something else is wrong\nnginx: configuration file test failed";
        String before = Files.readString(SiteBans.file());
        Files.writeString(BannedAddresses.file, "198.51.100.66\n198.51.100.67\n");
        ASKED.clear();
        SiteBans.follow();
        check("the file goes back as it was, nginx reads nothing", Files.readString(SiteBans.file()).equals(before) && ASKED.equals(List.of("test")));
        SiteBans.follow();
        check("the same text is not asked again at every look", ASKED.size() == 1);
        check("the choice says why, and is not made", "sitesRefused{said=nginx: configuration file test failed}".equals(refusal(false)) && SiteBans.status().getBoolean("on"));
        nginxSays = null;
        SiteBans.set(true);
        check("once nginx is right, the page's button writes it", denied().size() == 2);

        OUT.println("\n== The sites left out ==");
        check("the choice", refusal(false) == null && !SiteBans.status().getBoolean("on") && denied().isEmpty());
        ASKED.clear();
        Files.writeString(BannedAddresses.file, "198.51.100.68\n");
        SiteBans.follow();
        AddressBans.add("203.0.113.5", 60, "");
        check("a new ban does not touch the sites", denied().isEmpty() && ASKED.isEmpty());
        check("the panel refuses it all the same", BannedAddresses.isBanned("203.0.113.5"));
        check("closed again: the bans of now", refusal(true) == null && denied().equals(List.of("deny 198.51.100.68;", "deny 203.0.113.5;")));
        Files.writeString(SiteBans.file(), "  # OFF, by me\n");
        SiteBans.follow();
        check("\"# off\" written by hand counts, and the file stays as it was written", Files.readString(SiteBans.file()).equals("  # OFF, by me\n"));
        Files.delete(SiteBans.file());
        SiteBans.follow();
        check("the file taken away by hand: it stays away, and the page says the sites do not look at the bans", !Files.exists(SiteBans.file()) && !SiteBans.status().getBoolean("on"));
        HandEdits.use(SiteBans.place());
        check("  the panel's, asked for on the page: written", denied().size() == 2 && SiteBans.status().getBoolean("on"));
        Path elsewhere = Files.writeString(dir.resolve("other"), "deny 192.0.2.1;\ndeny 203.0.113.5;\n");
        Files.delete(SiteBans.file());
        Files.createSymbolicLink(SiteBans.file(), elsewhere);
        AddressBans.add("203.0.113.6", 60, "");
        SiteBans.follow();
        String followed = Files.readString(elsewhere);
        check("a link to a file of somebody's: a new ban goes in their file, after their lines, and the link stays", Files.isSymbolicLink(SiteBans.file())
                && followed.equals("deny 192.0.2.1;\ndeny 203.0.113.5;\ndeny 203.0.113.6;\n"));
        check("  the panel's address they left out stays out, and the page says it", HandEdits.shown(List.of(SiteBans.place())).getJSONObject(0)
                .getJSONArray("panels").toList().contains("deny 198.51.100.68;"));
        HandEdits.use(SiteBans.place());
        check("  the panel's, asked for: a file of its own", !Files.isSymbolicLink(SiteBans.file()) && Files.readString(elsewhere).equals(followed) && denied().size() == 3);
        AddressBans.remove("203.0.113.6");

        OUT.println("\n== Lines written by hand ==");
        Files.writeString(SiteBans.file(), Files.readString(SiteBans.file()).replace("deny 203.0.113.5;\n", "") + "allow 192.0.2.7;\ndeny 192.0.2.0/24;\n");
        AddressBans.add("203.0.113.9", 60, "");
        check("a new ban is added after them, one of the panel's taken away is not put back", denied().equals(List.of("deny 198.51.100.68;", "allow 192.0.2.7;", "deny 192.0.2.0/24;", "deny 203.0.113.9;")));
        AddressBans.remove("203.0.113.9");
        check("  its end takes away its own line only", denied().equals(List.of("deny 198.51.100.68;", "allow 192.0.2.7;", "deny 192.0.2.0/24;")));
        check("  and the page shows them", HandEdits.list(List.of(SiteBans.place())).size() == 1);
        check("the sites left out: their lines stay", refusal(false) == null && denied().equals(List.of("allow 192.0.2.7;", "deny 192.0.2.0/24;")) && !SiteBans.status().getBoolean("on"));
        check("  and back", refusal(true) == null && denied().containsAll(List.of("allow 192.0.2.7;", "deny 192.0.2.0/24;", "deny 198.51.100.68;", "deny 203.0.113.5;")) && SiteBans.status().getBoolean("on"));
        HandEdits.use(SiteBans.place());
        check("  the panel's, asked for: only its own", denied().equals(List.of("deny 198.51.100.68;", "deny 203.0.113.5;")) && HandEdits.list(List.of(SiteBans.place())).isEmpty());

        OUT.println("\n== The list not read ==");
        Files.delete(BannedAddresses.file);
        Files.createDirectory(BannedAddresses.file);
        before = Files.readString(SiteBans.file());
        SiteBans.follow();
        check("a folder in its place counts as no file", !Files.readString(SiteBans.file()).equals(before) || denied().equals(List.of("deny 203.0.113.5;")));
        JSONObject status = SiteBans.status();
        check("the page: on, how many, and that nginx reads the folder", status.getBoolean("on") && status.getInt("count") == 1 && status.getBoolean("read") && status.getBoolean("nginx"));
        Files.writeString(HttpRedirect.nginxConf, "http {\n}\n");
        check("an nginx.conf that does not read the folder is said, with the line it lacks", !SiteBans.status().getBoolean("read") && SiteBans.status().getString("line").equals(HttpRedirect.INCLUDE));

        OUT.println("\n" + done + " checks, " + failed + " failed");
        System.exit(failed == 0 ? 0 : 1);
    }
}
