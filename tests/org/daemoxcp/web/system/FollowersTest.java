package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.DnsSetup.Check;
import org.daemoxcp.web.system.DnsSetup.State;
import org.daemoxcp.web.util.Shell;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;

/**
 * What a web server's DNS and time zone have around them ({@link Followers}, 29/12/2026): PHP's jails get the server's, and
 * are looked at after a change; what starts again after a change of time zone, in the jails too.
 *
 * Run it from the project's folder: java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.FollowersTest
 */
public class FollowersTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static Shell.Result r(boolean ok, String... c) { return new Shell.Result(ok ? 0 : 1, "", false, List.of(c)); }

    static List<String> started(List<String> calls) { return List.copyOf(calls).stream().filter(c -> c.matches(".* onere(start|load)")).toList(); }

    public static void main(String[] args) throws Exception {
        I18n.setCurrent("en");
        Path dir = Files.createTempDirectory("followers").toRealPath();
        PhpJails.jailsRoot = Files.createDirectories(dir.resolve("jails")).toString();
        PhpJails.confDir = Files.createDirectories(dir.resolve("jail.conf.d")).toString();
        DnsSetup.resolvConf = Files.writeString(dir.resolve("resolv.conf"), "nameserver 192.0.2.1\n");
        Followers.localtime = Files.writeString(dir.resolve("localtime"), "TZif Rome");
        List<Path> jails = new ArrayList<>();
        for (String v : List.of("php84", "php85")) {
            Files.writeString(Path.of(PhpJails.confDir, "daemoxcp_" + v + ".conf"), "daemoxcp_" + v + " { }\n");
            jails.add(Files.createDirectories(Path.of(PhpJails.jailsRoot, v, "etc")));
        }
        List<String> calls = new ArrayList<>();
        // Only PHP 8.5's jail is running; in it cron is on, and names are found or not.
        boolean[] found = {true}, starts = {true};
        DnsSetup.state = Files.createDirectories(dir.resolve("state"));
        DnsSetup.patience = DnsSetup.pause = java.time.Duration.ZERO;
        PhpJails.runner = (t, env, c) -> r(String.join(" ", c).contains("php85"), c);
        DnsSetup.runner = (t, c) -> {
            String all = String.join(" ", c);
            calls.add(all);
            return r(all.contains("getent") ? found[0] : !all.contains("syslogd onestatus") && (starts[0] || !all.contains("fail2ban onerestart")), c);
        };

        System.out.println("== PHP's jails have the server's ==");
        Files.writeString(jails.get(0).resolve("resolv.conf"), "nameserver 198.51.100.1\n");
        Followers.follow();
        boolean both = true;
        for (Path e : jails) both &= Files.readString(e.resolve("resolv.conf")).equals("nameserver 192.0.2.1\n") && Files.readString(e.resolve("localtime")).equals("TZif Rome")
                && PosixFilePermissions.toString(Files.getPosixFilePermissions(e.resolve("resolv.conf"))).equals("rw-r--r--");
        check("each jail: the server's DNS and time zone, readable by the sites", both);
        // 30/12/2026: written r--r--r--, the next start put them right, and to the program of 1.0.6 that ran the update it was a fault.
        List<String> left = new java.util.ArrayList<>();
        for (Path e : jails) left.addAll(PhpJails.readable(e.getParent()));
        check("  with the rights a start gives them: the next one has nothing to do " + left, left.stream().noneMatch(x -> x.endsWith("/etc/resolv.conf") || x.endsWith("/etc/localtime")));
        var made = Files.getLastModifiedTime(jails.get(0).resolve("resolv.conf"));
        Thread.sleep(20);
        Followers.follow();
        check("again: nothing written", Files.getLastModifiedTime(jails.get(0).resolve("resolv.conf")).equals(made));
        Files.writeString(DnsSetup.resolvConf, "nameserver 127.0.0.1\n");
        Files.writeString(Followers.localtime, "TZif Tokyo");
        Followers.follow();
        check("the server's change: followed", Files.readString(jails.get(1).resolve("resolv.conf")).contains("127.0.0.1") && Files.readString(jails.get(1).resolve("localtime")).equals("TZif Tokyo"));
        Files.writeString(DnsSetup.resolvConf, "");
        Followers.follow();
        check("the server's file empty for an instant: the jail keeps its own", Files.readString(jails.get(1).resolve("resolv.conf")).contains("127.0.0.1"));
        Files.writeString(DnsSetup.resolvConf, "nameserver 192.0.2.9\n");
        Path outside = Files.writeString(dir.resolve("outside"), "the server's own\n");
        Files.delete(jails.get(1).resolve("resolv.conf"));
        Files.createSymbolicLink(jails.get(1).resolve("resolv.conf"), outside);
        Followers.follow();
        check("a link put in the jail: what it leads to is not written", Files.readString(outside).equals("the server's own\n"));

        System.out.println("\n== The look after a change ==");
        List<Check> out = new ArrayList<>();
        Followers.look(null, true, out);
        check("the running jail alone: its PHP finds names " + out, out.size() == 1 && out.get(0).state() == State.OK && out.get(0).text().contains("8.5"));
        found[0] = false;
        out.clear();
        Followers.look(null, true, out);
        check("  and when it does not, the change is not good", out.size() == 1 && out.get(0).state() == State.BAD);

        System.out.println("\n== The time zone ==");
        calls.clear();
        List<String> not = TimeSetup.readersAgain();
        List<String> again = calls.stream().filter(c -> c.endsWith("onerestart")).toList();
        check("all of them did", not.isEmpty() && !TimeSetup.owes());
        check("what is on starts again, fail2ban after the others, then cron in the running jail " + again, again.equals(List.of("/usr/sbin/service cron onerestart",
                "/usr/sbin/service fail2ban onerestart", "/usr/sbin/jexec daemoxcp_php85 /usr/sbin/service cron onerestart")));
        starts[0] = false;
        not = TimeSetup.readersAgain();
        check("one that does not start again is named, the others go on " + not, not.equals(List.of("fail2ban")) && !new TimeSetup.Change(null, not).warning().isEmpty());
        starts[0] = true;

        System.out.println("\n== A change of time zone cut halfway ==");
        calls.clear();
        DnsSetup.Runner whole = DnsSetup.runner;
        DnsSetup.runner = (l, c) -> {
            if (String.join(" ", c).endsWith("service cron onerestart")) throw new Error("the window was closed");
            return whole.run(l, c);
        };
        try { TimeSetup.readersAgain(); check("the cut came", false); } catch (Error e) { check("the cut came: what is left is written down", TimeSetup.owes()); }
        DnsSetup.runner = whole;
        calls.clear();
        TimeSetup.finishCut();
        check("it is gone through again from the one that was cut " + calls, !TimeSetup.owes() && calls.stream().filter(c -> c.matches(".* onere(start|load)")).toList().getFirst().endsWith("service cron onerestart")
                && calls.stream().noneMatch(c -> c.endsWith("syslogd onerestart")));
        calls.clear();
        TimeSetup.finishCut();
        check("  once only", calls.isEmpty());
        TimeSetup.readersAgain();
        List<String> every = started(calls);
        calls.clear();
        try {
            TimeSetup.readers(false, () -> { throw new Error("the window was closed"); });
            check("the cut came", false);
        } catch (Error e) {
            check("cut right after the zone was changed: nothing started again yet, and it is written down", TimeSetup.owes() && started(calls).isEmpty());
        }
        TimeSetup.finishCut();
        check("  all of them are, then " + started(calls), !TimeSetup.owes() && !every.isEmpty() && started(calls).equals(every));
        calls.clear();
        check("a change that is refused: nobody started again, nothing written down", TimeSetup.readers(false, () -> false).isEmpty() && started(calls).isEmpty() && !TimeSetup.owes());
        Path state = DnsSetup.state;
        DnsSetup.state = Files.writeString(dir.resolve("full"), "no folder here");
        boolean[] changed = {false};
        TimeSetup.readers(false, () -> changed[0] = true);
        DnsSetup.state = state;
        check("their names cannot be written: the zone is not changed at all", !changed[0]);

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
