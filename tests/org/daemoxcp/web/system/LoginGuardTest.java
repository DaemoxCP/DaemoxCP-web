package org.daemoxcp.web.system;

import org.daemoxcp.web.util.Shell;
import org.json.JSONObject;

import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SortedSet;
import java.util.TreeSet;

/**
 * The Fail2ban page's rules (LoginGuard, 28/12/2026), with a fail2ban of the test's own that reads the jail.local of a
 * folder: the numbers, SSH in or out of the bans, the addresses never banned, a ban by hand and its end.
 *
 * What matters: a change fail2ban does not take leaves the file as it was; a line written by hand is never replaced; a
 * list not read is never "nobody banned".
 *
 * java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.LoginGuardTest
 */
public class LoginGuardTest {

    static int failed = 0, done = 0;
    static final PrintStream OUT = System.out;

    static void check(String what, boolean ok) {
        done++;
        OUT.println((ok ? "  OK   " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    interface Work { void run() throws Exception; }

    static void refused(String what, String key, Work work) throws Exception {
        String said = null;
        try { work.run(); } catch (LoginGuard.Refused e) { said = e.key; }
        check(what + ": " + key + (key.equals(said) ? "" : ", it said " + said), key.equals(said));
    }

    // ---------- a fail2ban ----------

    static boolean running = true, refusesFiles = false, refusesReload = false;
    static String elsewhere = null, unread = null;
    static final List<String> ASKED = new ArrayList<>();
    static final Map<String, Map<String, String>> BANNED = new LinkedHashMap<>();

    static Shell.Result says(int code, String text) { return new Shell.Result(code, text, false, List.of()); }

    static Shell.Result fail2ban(List<String> a) {
        String asked = String.join(" ", a);
        ASKED.add(asked);
        String j = Fail2ban.JAIL;
        try {
            if (asked.equals("-d")) {
                String text = Files.isRegularFile(Fail2ban.jailLocal) ? Files.readString(Fail2ban.jailLocal) : "";
                if (refusesFiles) return says(255, "ERROR Failed during configuration: File contains parsing errors");
                if (!JailSection.has(text, j)) return says(0, "['add', 'sshd', 'auto']\n");
                StringBuilder out = new StringBuilder("['set', 'syslogsocket', 'auto']\n['add', '" + j + "', 'polling']\n['set', 'sshd', 'maxretry', 99]\n");
                out.append("['set', '" + j + "', 'maxretry', " + (elsewhere != null ? elsewhere : one(text, "maxretry", "5")) + "]\n");
                out.append("['set', '" + j + "', 'findtime', '" + one(text, "findtime", "10m") + "']\n");
                out.append("['set', '" + j + "', 'bantime', '" + one(text, "bantime", "10m") + "']\n");
                List<String> never = JailSection.value(text, j, "ignoreip");
                if (never != null) out.append("['set', '" + j + "', 'addignoreip', '" + String.join("', '", String.join(" ", never).split("\\s+")) + "']\n");
                List<String> action = JailSection.value(text, j, "action");
                if (action != null) for (String l : action) out.append("['set', '" + j + "', 'addaction', '" + l.split("\\[")[0] + "']\n");
                return says(0, out.toString());
            }
            if (asked.startsWith("--str2sec ")) return a.get(1).equals("10m") ? says(0, "600\n") : says(1, "ERROR");
            if (!running) return says(255, "ERROR Failed to access socket path");
            if (asked.equals("ping")) return says(0, "Server replied: pong\n");
            if (asked.startsWith("reload")) return refusesReload && !asked.contains("--restart " + j + " again") && ASKED.stream().filter(x -> x.startsWith("reload")).count() == 1 ? says(255, "ERROR no") : says(0, "OK\n");
            if (asked.equals("status")) return says(0, "Status\n|- Number of jail:\t" + BANNED.size() + "\n`- Jail list:\t" + String.join(", ", BANNED.keySet()) + "\n");
            if (a.getFirst().equals("get")) {
                if (a.get(1).equals(unread)) return says(255, "ERROR busy");
                StringBuilder out = new StringBuilder();
                BANNED.getOrDefault(a.get(1), Map.of()).forEach((ip, when) -> out.append(ip).append(" \t").append(when).append('\n'));
                return says(0, out.toString());
            }
            if (a.getFirst().equals("set") && a.get(2).equals("unbanip")) { BANNED.get(a.get(1)).remove(a.get(3)); return says(0, "1\n"); }
            if (a.getFirst().equals("unban")) { BANNED.values().forEach(m -> m.remove(a.get(1))); return says(0, "1\n"); }
        } catch (Exception e) {
            return says(1, e.toString());
        }
        return says(1, "ERROR not known: " + asked);
    }

    static String one(String text, String key, String otherwise) {
        List<String> v = JailSection.value(text, Fail2ban.JAIL, key);
        return v == null ? otherwise : v.getFirst();
    }

    static final String HAND = "# mine\n[sshd]\nenabled = true\nmaxretry = 2\n\n";
    static String jail() throws Exception { return Files.readString(Fail2ban.jailLocal); }
    static void start() throws Exception {
        java.util.function.Supplier<SortedSet<Integer>> ssh = LoginGuard.sshPorts;
        LoginGuard.sshPorts = () -> ports(22);
        // The jail of the versions up to 1.0.6: SSH closed too.
        String all = Fail2ban.jailText().replace(LoginGuard.pfLine(ports(22)), LoginGuard.pfLine(new TreeSet<>()))
                .replace(String.join("\n", LoginGuard.actionComment(ports(22))), String.join("\n", LoginGuard.actionComment(new TreeSet<>())));
        LoginGuard.sshPorts = ssh;
        Files.writeString(Fail2ban.jailLocal, HAND + all + "\n[last]\nenabled = false\n");
        BANNED.clear();
        BANNED.put("sshd", new LinkedHashMap<>());
        BANNED.put(Fail2ban.JAIL, new LinkedHashMap<>());
        ASKED.clear();
        running = true;
        refusesFiles = refusesReload = false;
        elsewhere = unread = null;
    }

    static TreeSet<Integer> ports(Integer... p) { return new TreeSet<>(List.of(p)); }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("guard");
        Fail2ban.jailLocal = dir.resolve("jail.local");
        BannedAddresses.file = dir.resolve("banned-addresses");
        AddressBans.file = dir.resolve("banned-by-hand.list");
        Instant[] now = {Instant.parse("2026-12-28T10:00:00Z")};
        AddressBans.clock = () -> now[0];
        String[] rules = {null};
        AddressBans.pf = r -> { rules[0] = r; return null; };
        AddressBans.held = () -> rules[0] == null || rules[0].isEmpty() ? null : List.of();
        AddressBans.pfctl = a -> "";
        FtpGuard.etc = dir.resolve("fail2ban");
        LoginGuard.client = LoginGuardTest::fail2ban;
        LoginGuard.installed = () -> true;
        SortedSet<Integer>[] ssh = new SortedSet[]{ports(22)};
        LoginGuard.sshPorts = () -> ssh[0];
        LoginGuard.ownAddresses = () -> List.of("192.0.2.10", "127.0.0.1");
        LoginGuard.zone = () -> ZoneId.of("Europe/Rome");
        String you = "203.0.113.77";

        OUT.println("\n== The page ==");
        start();
        JSONObject s = LoginGuard.status(you), g = s.getJSONObject("guard");
        check("the numbers of the jail", g.getBoolean("read") && g.getInt("tries") == 5 && g.getInt("window") == 600 && g.getInt("lasts") == 3600);
        check("SSH closed too, as the panel wrote it up to 1.0.6", g.getString("ssh").equals("closed") && g.getJSONArray("leftOpen").isEmpty());
        check("the machine itself never banned, and not to be taken away", s.getJSONArray("never").length() == 2 && s.getJSONArray("never").getJSONObject(0).getBoolean("always"));
        check("nobody banned, everything read", s.getJSONArray("bans").isEmpty() && s.getJSONArray("notRead").isEmpty());
        Files.writeString(Fail2ban.jailLocal, jail().replace("findtime = 600\n", "findtime = 10m\n"));
        check("a time written by hand as 10m", LoginGuard.status(you).getJSONObject("guard").getInt("window") == 600);
        BANNED.get(Fail2ban.JAIL).put("198.51.100.66", "2026-12-28 10:30:00 + 3600 = 2026-12-28 11:30:00");
        BANNED.get("sshd").put("198.51.100.67", "2026-12-28 10:30:00 + -1 = 9999-12-31 23:59:59");
        s = LoginGuard.status(you);
        JSONObject first = s.getJSONArray("bans").getJSONObject(1), second = s.getJSONArray("bans").getJSONObject(0);
        check("a ban's end, from the server's zone to UTC", first.getString("until").equals("2026-12-28T10:30:00Z") && first.getString("since").equals("2026-12-28T09:30:00Z") && first.getString("jail").equals(Fail2ban.JAIL));
        check("a ban of another jail, for ever", second.isNull("until") && second.getString("jail").equals("sshd"));
        unread = "sshd";
        s = LoginGuard.status(you);
        check("a jail that does not answer is said, never taken for empty", s.getJSONArray("notRead").toList().equals(List.of("sshd")) && s.getJSONArray("bans").length() == 1);
        check("a line not understood is a list not read", LoginGuard.list("x", "198.51.100.66 something else\n", ZoneId.of("UTC")) == null);
        running = false;
        s = LoginGuard.status(you);
        check("fail2ban stopped: said, its numbers still read from its files", !s.getBoolean("running") && s.getJSONObject("guard").getBoolean("read"));
        Files.delete(Fail2ban.jailLocal);
        check("no jail.local: nothing to choose", !LoginGuard.status(you).getJSONObject("guard").getBoolean("read"));

        OUT.println("\n== The numbers ==");
        start();
        String before = jail();
        LoginGuard.numbers(3, 300, 86400);
        check("only the three lines change", jail().equals(before.replace("maxretry = 5\n", "maxretry = 3\n").replace("findtime = 600", "findtime = 300").replace("bantime  = 3600", "bantime  = 86400")));
        check("the others' numbers stay", jail().startsWith(HAND));
        check("fail2ban reads that jail again, its bans kept", ASKED.contains("reload " + Fail2ban.JAIL));
        for (int[] bad : new int[][]{{0, 600, 3600}, {101, 600, 3600}, {-1, 600, 3600}}) refused(bad[0] + " tries", "tries", () -> LoginGuard.numbers(bad[0], bad[1], bad[2]));
        for (long bad : new long[]{29, 86401, -1, 0}) refused("within " + bad + " s", "window", () -> LoginGuard.numbers(5, bad, 3600));
        for (long bad : new long[]{59, 31_536_001, -1, 0}) refused("for " + bad + " s", "lasts", () -> LoginGuard.numbers(5, 600, bad));
        start();
        elsewhere = "4";
        refused("another file says otherwise", "elsewhere", () -> LoginGuard.numbers(9, 600, 3600));
        check("  and the file is as it was", jail().equals(before) && ASKED.stream().noneMatch(a -> a.startsWith("reload")));
        start();
        refusesFiles = true;
        refused("fail2ban refuses its files", "fileRefused", () -> LoginGuard.numbers(9, 600, 3600));
        check("  and the file is as it was", jail().equals(before));
        start();
        refusesReload = true;
        refused("fail2ban does not take it", "notTaken", () -> LoginGuard.numbers(9, 600, 3600));
        check("  and the file is as it was, read again", jail().equals(before) && ASKED.getLast().startsWith("reload --restart"));
        start();
        running = false;
        LoginGuard.numbers(9, 600, 3600);
        check("fail2ban stopped: the file changes, it reads it at its start", jail().contains("maxretry = 9") && ASKED.stream().noneMatch(a -> a.startsWith("reload")));
        Files.writeString(Fail2ban.jailLocal, HAND);
        refused("no jail of the panel's", "noJail", () -> LoginGuard.numbers(9, 600, 3600));
        LoginGuard.installed = () -> false;
        refused("no fail2ban", "notInstalled", () -> LoginGuard.numbers(9, 600, 3600));
        LoginGuard.installed = () -> true;

        OUT.println("\n== SSH ==");
        Files.writeString(Fail2ban.jailLocal, Fail2ban.jailText());
        g = LoginGuard.status(you).getJSONObject("guard");
        check("a new jail leaves SSH out, and says it", g.getString("ssh").equals("open") && g.getJSONArray("leftOpen").toList().equals(List.of(22)) && jail().contains("SSH still answers"));
        LoginGuard.ssh(true);
        check("  and the page closes it", LoginGuard.status(you).getJSONObject("guard").getString("ssh").equals("closed"));
        ssh[0] = ports(22, 2222);
        Files.writeString(Fail2ban.jailLocal, Fail2ban.jailText());
        check("  every port of sshd's", LoginGuard.status(you).getJSONObject("guard").getJSONArray("leftOpen").toList().equals(List.of(22, 2222)));
        ssh[0] = ports(22);
        start();
        LoginGuard.ssh(false);
        check("left out: every port but 22", jail().contains("action   = pf[name=" + Fail2ban.JAIL + ", port=\"1:21,23:65535\"]\n           " + Fail2ban.PANEL_ACTION + "\n"));
        check("the comment above says it too", jail().contains("SSH still answers") && !jail().contains("SSH included"));
        check("the jail starts again, for its action", ASKED.contains("reload --restart " + Fail2ban.JAIL));
        g = LoginGuard.status(you).getJSONObject("guard");
        check("the page says open, port 22", g.getString("ssh").equals("open") && g.getJSONArray("leftOpen").toList().equals(List.of(22)));
        AddressBans.add("203.0.113.5", 60, "");
        check("the bans by hand follow", rules[0].contains("1:21, 23:65535"));
        String open = jail();
        LoginGuard.ssh(true);
        check("closed again: the file is as it was at first", jail().equals(before));
        check("the bans by hand follow at once", rules[0].contains("block drop in quick from"));
        LoginGuard.ssh(false);
        check("open again: as the first time", jail().equals(open));
        ssh[0] = ports(2222);
        g = LoginGuard.status(you).getJSONObject("guard");
        check("sshd moved: the page can tell", g.getString("ssh").equals("open") && g.getJSONArray("leftOpen").toList().equals(List.of(22)) && g.getJSONArray("sshPorts").toList().equals(List.of(2222)));
        LoginGuard.ssh(false);
        check("  and the choice made again follows it", jail().contains("port=\"1:2221,2223:65535\""));
        ssh[0] = ports(22, 2222);
        LoginGuard.ssh(false);
        check("two ports", jail().contains("port=\"1:21,23:2221,2223:65535\""));
        ssh[0] = ports();
        refused("sshd's port not known", "noSshd", () -> LoginGuard.ssh(false));
        ssh[0] = ports(22);
        Files.writeString(Fail2ban.jailLocal, before.replace("actiontype=<allports>]", "port=\"2096\"]"));
        String handmade = jail();
        check("a rule written by hand is said as such", LoginGuard.status(you).getJSONObject("guard").getString("ssh").equals("other"));
        refused("  and never replaced", "ownAction", () -> LoginGuard.ssh(true));
        check("  the file as it was", jail().equals(handmade));

        Files.writeString(Fail2ban.jailLocal, HAND + Fail2banTest.JAIL_OF_1_0_6);
        check("the jail of the versions before is the panel's own: closed to SSH too", LoginGuard.status(you).getJSONObject("guard").getString("ssh").equals("closed"));
        LoginGuard.ssh(false);
        check("  and its comment, which told of the action before, goes with it", !jail().contains("ALL the ports are blocked") && !jail().contains("#   action = pf[") && jail().contains("SSH still answers")
                && jail().split("hands the same addresses", -1).length == 2);

        OUT.println("\n== The addresses never banned ==");
        start();
        BANNED.get(Fail2ban.JAIL).put("198.51.100.66", "2026-12-28 10:30:00 + 3600 = 2026-12-28 11:30:00");
        Files.deleteIfExists(AddressBans.file);
        AddressBans.add("198.51.100.0/28", 0, "");
        check("an address is added after the others", LoginGuard.neverAdd("198.51.100.66").equals("198.51.100.66") && one(jail(), "ignoreip", "").equals("127.0.0.1/8 ::1 198.51.100.66"));
        check("  and its ban ends", BANNED.get(Fail2ban.JAIL).isEmpty());
        refused("the same again", "neverAlready", () -> LoginGuard.neverAdd("198.51.100.66"));
        refused("one inside a network banned by hand", "neverInside", () -> LoginGuard.neverAdd("198.51.100.5"));
        refused("no address", "address.empty", () -> LoginGuard.neverAdd(""));
        refused("two addresses", "address.address", () -> LoginGuard.neverAdd("198.51.100.66 0.0.0.0/0"));
        refused("the whole internet", "address.prefix", () -> LoginGuard.neverAdd("0.0.0.0/0"));
        check("a network, whose banned addresses are freed", LoginGuard.neverAdd("198.51.100.0/24").equals("198.51.100.0/24") && AddressBans.list().isEmpty());
        check("taken away", LoginGuard.neverRemove("198.51.100.66").equals("198.51.100.66") && one(jail(), "ignoreip", "").equals("127.0.0.1/8 ::1 198.51.100.0/24"));
        refused("one that is not there", "neverNot", () -> LoginGuard.neverRemove("198.51.100.66"));
        refused("the machine itself stays", "neverAlways", () -> LoginGuard.neverRemove("127.0.0.1/8"));
        Files.createDirectories(dir.resolve("fail2ban/jail.d"));
        Files.createDirectories(dir.resolve("fail2ban/filter.d"));
        FtpGuard.ensure(l -> {});
        check("the FTP jail has the same ones", Files.readString(FtpGuard.jail()).contains("\nignoreip = 127.0.0.1/8 ::1 198.51.100.0/24\n"));
        refusesFiles = true;
        FtpGuard.ensure(l -> {});
        check("  and keeps them when fail2ban does not say its list", Files.readString(FtpGuard.jail()).contains("\nignoreip = 127.0.0.1/8 ::1 198.51.100.0/24\n"));
        refusesFiles = false;
        LoginGuard.neverRemove("198.51.100.0/24");
        check("  and follows the page's change", Files.readString(FtpGuard.jail()).contains("\nignoreip = 127.0.0.1/8 ::1\n"));
        // The text the panel up to 1.0.6 left there: until 30/12/2026 the first start after it took it for changed by hand.
        Redrawn.forget("ftp-ban-jail");
        Files.writeString(FtpGuard.jail(), FtpGuard.jailText(List.of()));
        HandEdits.previous = () -> "1.0.6";
        FtpGuard.ensure(l -> {});
        check("  and is the panel's as 1.0.6 left it too: the addresses written, nothing said changed by hand",
                Files.readString(FtpGuard.jail()).contains("\nignoreip = 127.0.0.1/8 ::1\n") && HandEdits.list(FtpGuard.places()).isEmpty());
        HandEdits.previous = () -> null;

        OUT.println("\n== A ban by hand ==");
        start();
        Files.deleteIfExists(AddressBans.file);
        AddressBans.refresh(true);
        BANNED.get(Fail2ban.JAIL).put("198.51.100.66", "2026-12-28 10:30:00 + 3600 = 2026-12-28 11:30:00");
        BANNED.get("sshd").put("198.51.100.66", "2026-12-28 10:30:00 + 3600 = 2026-12-28 11:30:00");
        check("for two days, in place of the panel's jail's", LoginGuard.ban("198.51.100.66", 172800, "again", you).equals("198.51.100.66") && BANNED.get(Fail2ban.JAIL).isEmpty()
                && AddressBans.list().getFirst().until().equals(Instant.parse("2026-12-30T10:00:00Z")));
        check("  another jail's stays: it guards something else", BANNED.get("sshd").size() == 1);
        check("an IPv6 address becomes its network, and the answer says so", LoginGuard.ban("2001:db8:1:2::9", 0, "", you).equals("2001:db8:1:2::/64"));
        for (long bad : new long[]{-1, 1, 59, 31_536_001}) refused("for " + bad + " s", "lasts", () -> LoginGuard.ban("198.51.100.9", bad, "", you));
        refused("a note with a new line", "note", () -> LoginGuard.ban("198.51.100.9", 60, "a\n0.0.0.0/0", you));
        refused("yourself", "not.you", () -> LoginGuard.ban(you, 60, "", you));
        refused("this server", "not.server", () -> LoginGuard.ban("192.0.2.10", 60, "", you));
        refused("a name", "address.address", () -> LoginGuard.ban("example.net", 60, "", you));
        LoginGuard.neverAdd("198.51.100.200");
        refused("one never banned", "not.never", () -> LoginGuard.ban("198.51.100.200", 60, "", you));
        refused("a network with one of them", "not.never", () -> LoginGuard.ban("198.51.100.0/24", 60, "", you));
        running = false;
        refused("  with fail2ban stopped too: its files say it", "not.never", () -> LoginGuard.ban("198.51.100.200", 60, "", you));
        running = refusesFiles = true;
        int there = AddressBans.list().size();
        refused("fail2ban cannot read its files: not known who is never banned, so nobody is", "neverNotRead", () -> LoginGuard.ban("198.51.100.9", 60, "", you));
        check("  nothing was added", AddressBans.list().size() == there);
        refusesFiles = false;
        String cloudflare = CloudflareRanges.v4().getFirst();
        refused("Cloudflare (" + cloudflare + ")", "not.proxies", () -> LoginGuard.ban(cloudflare.substring(0, cloudflare.indexOf('/')), 60, "", you));

        OUT.println("\n== The end of a ban ==");
        check("every ban of the address, by hand and of every jail", LoginGuard.unbanAsked("198.51.100.66").isEmpty() && BANNED.get("sshd").isEmpty()
                && AddressBans.list().stream().noneMatch(b -> b.address().equals("198.51.100.66")));
        refused("one that is not banned", "notBanned", () -> LoginGuard.unbanAsked("198.51.100.66"));
        refused("something that is not an address", "notBanned", () -> LoginGuard.unbanAsked("--all"));
        check("  never handed to fail2ban", ASKED.stream().noneMatch(a -> a.contains("--all")));
        LoginGuard.ban("203.0.112.0/24", 60, "", you);
        LoginGuard.ban("203.0.112.9", 60, "", you);
        check("still inside a banned network: said", LoginGuard.unbanAsked("203.0.112.9").equals(List.of("203.0.112.0/24")));
        LoginGuard.installed = () -> false;
        check("without fail2ban a ban by hand works, and ends", LoginGuard.ban("198.51.100.9", 60, "", you).equals("198.51.100.9") && LoginGuard.unbanAsked("198.51.100.9").isEmpty());
        s = LoginGuard.status(you);
        check("  and the page says fail2ban is not there", !s.getBoolean("installed") && !s.getJSONObject("guard").getBoolean("read") && s.getJSONArray("bans").length() == 2);

        OUT.println(failed == 0 ? "\nALL OK (" + done + " checks)" : "\n" + failed + " FAILED of " + done);
        System.exit(failed == 0 ? 0 : 1);
    }
}
