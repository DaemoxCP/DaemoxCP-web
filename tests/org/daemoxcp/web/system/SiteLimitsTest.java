package org.daemoxcp.web.system;

import org.daemoxcp.web.util.Shell;
import org.json.JSONObject;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * No site takes the whole machine (SiteLimits, 29/11/2026, security review, M7, the owner's decision): each site's
 * user at most 100 processes and half of the processors, with rctl.
 *
 *  1. the share of the processors, and the rules of a user (by uid);
 *  2. rctl.conf: the panel's block written, the administrator's lines kept, rewritten in its place, removed when there
 *     is no site, its uids read back;
 *  3. ensure(): the loader file (kern.racct.enable=1, 0644), rctl.conf, and the kernel only while it accounts
 *     resources: then a former site's rules taken away and every site's set again; nothing to do the next time;
 *  4. status(): on, or written and waiting for a restart;
 *  5. mysqli.allow_persistent Off in the panel's PHP file (read after php.ini) and in the installer's php.ini.
 *
 * Runs anywhere (its own files, no real command):
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.SiteLimitsTest
 */
public class SiteLimitsTest {

    private static int failures = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failures++;
    }

    static final class Kernel {
        String racct = "0", ncpu = "4";
        final List<String> calls = new ArrayList<>();
        String listed = "";
        boolean rctlFails;

        String sysctl(String name) {
            return switch (name) {
                case "kern.racct.enable" -> racct;
                case "hw.ncpu" -> ncpu;
                default -> "";
            };
        }

        Shell.Result rctl(List<String> args) {
            calls.add(String.join(" ", args));
            if (rctlFails) return new Shell.Result(1, "rctl: failed on purpose", false, args);
            return new Shell.Result(0, args.equals(List.of("-n")) ? listed : "", false, args);
        }
    }

    public static void main(String[] args) throws Exception {
        pure();
        Path base = Files.createTempDirectory("site-limits");
        Path savedLoader = SiteLimits.loaderFile, savedConf = SiteLimits.rctlConf, savedProgram = SiteLimits.rctlProgram;
        var savedSysctl = SiteLimits.sysctl;
        var savedRctl = SiteLimits.rctl;
        var savedSites = SiteLimits.sites;
        try {
            SiteLimits.loaderFile = base.resolve("boot/loader.conf.d/daemoxcp-web.conf");
            SiteLimits.rctlConf = base.resolve("rctl.conf");
            SiteLimits.rctlProgram = Files.writeString(base.resolve("rctl"), "#!/bin/sh\n");
            SiteLimits.rctlProgram.toFile().setExecutable(true);
            ensure(base);
        } finally {
            SiteLimits.loaderFile = savedLoader;
            SiteLimits.rctlConf = savedConf;
            SiteLimits.rctlProgram = savedProgram;
            SiteLimits.sysctl = savedSysctl;
            SiteLimits.rctl = savedRctl;
            SiteLimits.sites = savedSites;
            try (Stream<Path> s = Files.walk(base)) { s.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete()); }
        }
        persistent();
        System.out.println(failures == 0 ? "\nALL OK" : "\n" + failures + " CHECKS FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    static void pure() {
        System.out.println("== 1. The share and the rules ==");
        check("half of the processors, in percent of one: 1 -> 50, 2 -> 100, 4 -> 200, 16 -> 800",
                SiteLimits.cpuPercent(1) == 50 && SiteLimits.cpuPercent(2) == 100 && SiteLimits.cpuPercent(4) == 200 && SiteLimits.cpuPercent(16) == 800);
        check("  never under half of one", SiteLimits.cpuPercent(0) == 50);
        check("a user's rules, by uid: at most 100 processes, its share of the processors",
                SiteLimits.rules(1002, 4).equals(List.of("user:1002:maxproc:deny=100", "user:1002:pcpu:deny=200")));

        System.out.println("\n== 2. rctl.conf ==");
        SortedMap<Integer, String> users = new TreeMap<>(Map.of(1002, "site1_example", 1005, "shop_example"));
        String mine = "# The administrator's own\nloginclass:daemon:maxproc:deny=500\n";
        String w = SiteLimits.withBlock(mine, users, 4);
        check("the administrator's lines kept, the panel's block after them, a comment naming each user",
                w.startsWith(mine + "\n" + SiteLimits.BEGIN + "\n") && w.contains("user:1002:maxproc:deny=100 # site1_example\n")
                && w.contains("user:1005:pcpu:deny=200 # shop_example\n") && w.endsWith(SiteLimits.END + "\n"));
        check("  written again: the same text", SiteLimits.withBlock(w, users, 4).equals(w));
        String after = w + "# a line added later\n";
        check("  a line after the block stays, the block rewritten in its place", SiteLimits.withBlock(after, users, 2).contains("pcpu:deny=100")
                && SiteLimits.withBlock(after, users, 2).contains("# a line added later\n") && SiteLimits.withBlock(after, users, 2).startsWith(mine));
        String older = w + "\n" + w.substring(w.indexOf(SiteLimits.BEGIN)).replace(SiteLimits.BEGIN, SiteLimits.BEGAN);
        check("after a way back to 1.0.6 there are two blocks: the same rules are read once", SiteLimits.block(older).equals(SiteLimits.block(w)));
        String gone = older.replaceFirst("(" + java.util.regex.Pattern.quote(SiteLimits.BEGIN) + "\n)", "$1user:4999:maxproc:deny=" + SiteLimits.MAX_PROCESSES + " # gone\n");
        check("  nor those of a user who is no longer there", SiteLimits.block(gone).equals(SiteLimits.block(w)));
        check("  but one somebody changed is", SiteLimits.block(older.replaceFirst("user:1002:maxproc:deny=100", "user:1002:maxproc:deny=50")).startsWith("user:1002:maxproc:deny=50"));
        check("  written again there is one block", SiteLimits.withBlock(older, users, 4).equals(w));
        check("no site: the block goes, the administrator's lines stay", SiteLimits.withBlock(w, new TreeMap<>(), 4).equals(mine));
        check("no file, no site: nothing", SiteLimits.withBlock(null, new TreeMap<>(), 4).isEmpty());
        check("the block's uids read back, never a uid of the administrator's lines",
                SiteLimits.blockUids(w + "user:1007:maxproc:deny=5\n").equals(new java.util.TreeSet<>(List.of(1002, 1005))));
        // r4's mirror: rctl's rc script reads the first word of a line as the rule, the rest as a comment (rc.d/rctl).
        check("every rule line is one word, then its comment, as rc.d/rctl reads it", w.lines().filter(l -> l.startsWith("user:"))
                .allMatch(l -> l.split(" ", 2)[0].matches("user:[0-9]+:(maxproc|pcpu):deny=[0-9]+") && l.split(" ", 2)[1].startsWith("# ")));
    }

    static void ensure(Path base) throws Exception {
        System.out.println("\n== 3. ensure() ==");
        Kernel k = new Kernel();
        SiteLimits.sysctl = k::sysctl;
        SiteLimits.rctl = k::rctl;
        SortedMap<Integer, String> users = new TreeMap<>(Map.of(1002, "site1_example"));
        SiteLimits.sites = () -> users;
        Files.writeString(SiteLimits.rctlConf, "loginclass:daemon:maxproc:deny=500\n");
        SiteLimits.ensure();
        Path boot = SiteLimits.loaderFile.getParent().resolveSibling("loader.conf"), ledger = base.resolve("by-hand-loader");
        byte[] ours = Files.readAllBytes(SiteLimits.loaderFile);
        Files.delete(SiteLimits.loaderFile);
        HandEdits.in(ledger);
        Files.writeString(boot, "kern.racct.enable=1\n");
        check("the accounting turned on in loader.conf: nothing to say, nothing written", !HandEdits.tend(SiteLimits.accounting())
                && HandEdits.list(java.util.List.of(SiteLimits.accounting())).isEmpty() && !Files.exists(SiteLimits.loaderFile));
        Files.writeString(boot, "kern.racct.enable=0\n");
        HandEdits.tend(SiteLimits.accounting());
        var off = HandEdits.list(java.util.List.of(SiteLimits.accounting()));
        check("turned off there: it stays so, and the page shows it: " + off, off.size() == 1 && off.getFirst().yours().equals("kern.racct.enable=0")
                && off.getFirst().place().where().equals(boot.toString()) && !Files.exists(SiteLimits.loaderFile));
        HandEdits.use(SiteLimits.accounting());
        check("  the panel's asked for: its file is there, loader.conf as it was", java.util.Arrays.equals(Files.readAllBytes(SiteLimits.loaderFile), ours)
                && Files.readString(boot).equals("kern.racct.enable=0\n") && HandEdits.list(java.util.List.of(SiteLimits.accounting())).isEmpty());
        Files.delete(boot);
        check("the loader file: kern.racct.enable=1, 0644", Files.readAllLines(SiteLimits.loaderFile).equals(SiteLimits.LOADER_LINES)
                && PosixFilePermissions.toString(Files.getPosixFilePermissions(SiteLimits.loaderFile)).equals("rw-r--r--"));
        check("  rctl.conf: the administrator's rule and the site's block", Files.readString(SiteLimits.rctlConf).startsWith("loginclass:daemon:maxproc:deny=500\n")
                && Files.readString(SiteLimits.rctlConf).contains("user:1002:maxproc:deny=100 # site1_example"));
        check("  the kernel does not account yet: no rctl command at all", k.calls.isEmpty());
        check("status: written, waiting for a restart", SiteLimits.status().getBoolean("waitingForRestart") && !SiteLimits.status().getBoolean("accounting"));
        // While the restart is awaited, the next start writes nothing and says nothing (upgrade-panel.sh wants it silent).
        java.util.logging.Logger log = java.util.logging.Logger.getLogger(SiteLimits.class.getName());
        List<String> said = new ArrayList<>();
        java.util.logging.Handler h = new java.util.logging.Handler() {
            @Override public void publish(java.util.logging.LogRecord r) { said.add(r.getMessage()); }
            @Override public void flush() { }
            @Override public void close() { }
        };
        log.addHandler(h);
        SiteLimits.ensure();
        log.removeHandler(h);
        check("  the next start, still waiting: nothing written, nothing said (" + said + ")", said.isEmpty() && k.calls.isEmpty());

        k.racct = "1";
        users.put(1005, "shop_example");
        SiteLimits.ensure();
        check("after the restart, a second site: each site's rules set in the kernel (" + k.calls + ")",
                k.calls.containsAll(List.of("-a user:1002:maxproc:deny=100", "-a user:1002:pcpu:deny=200", "-a user:1005:maxproc:deny=100",
                        "-a user:1005:pcpu:deny=200")));
        k.listed = "user:1002:maxproc:deny=100\nuser:1002:pcpu:deny=200\nuser:1005:maxproc:deny=100\nuser:1005:pcpu:deny=200\n";
        k.calls.clear();
        SiteLimits.ensure();
        check("  the next start, the kernel already holding them: nothing touched (" + k.calls + ")", k.calls.equals(List.of("-n")));
        k.listed = "user:1002:maxproc:deny=100\nuser:1002:pcpu:deny=100\nuser:1005:maxproc:deny=100\nuser:1005:pcpu:deny=200\n";
        k.calls.clear();
        SiteLimits.ensure();
        check("  one rule different in the kernel (100% where 200% is due): that one replaced, the rest untouched (" + k.calls + ")",
                k.calls.equals(List.of("-n", "-r user:1002:pcpu", "-a user:1002:pcpu:deny=200")));
        k.listed = "user:1002:maxproc:deny=100\nuser:1002:pcpu:deny=200\nuser:1005:maxproc:deny=100\nuser:1005:pcpu:deny=200\n";
        users.remove(1002);
        k.calls.clear();
        SiteLimits.ensure();
        check("a former site: its rules taken away and never set again (" + k.calls + ")", k.calls.contains("-r user:1002:maxproc")
                && k.calls.contains("-r user:1002:pcpu") && k.calls.stream().noneMatch(c -> c.startsWith("-a user:1002:"))
                && !Files.readString(SiteLimits.rctlConf).contains("user:1002:"));
        k.listed = "user:1005:maxproc:deny=100\nuser:1005:pcpu:deny=200\nloginclass:daemon:maxproc:deny=500\n";
        JSONObject st = SiteLimits.status();
        check("status: on, 1 site, its 2 rules in force (the administrator's not counted)", st.getBoolean("accounting") && st.getInt("sites") == 1
                && st.getInt("rules") == 2 && st.getInt("maxProcesses") == 100 && st.getInt("cpuPercent") == 200);
        String conf = Files.readString(SiteLimits.rctlConf);
        k.calls.clear();
        k.racct = "0";
        SiteLimits.ensure();
        check("the next start with nothing new: the files as they were, no command", Files.readString(SiteLimits.rctlConf).equals(conf)
                && Files.readAllLines(SiteLimits.loaderFile).equals(SiteLimits.LOADER_LINES) && k.calls.isEmpty());

        System.out.println("\n== 4b. What is not read is never \"nothing\" (MAIL-PARITY.md stage 6) ==");
        k.racct = "1";
        k.listed = "user:1005:maxproc:deny=100\nuser:1005:pcpu:deny=200\n";
        SiteLimits.sites = () -> null;
        k.calls.clear();
        SiteLimits.ensure();
        check("/etc/passwd not read: rctl.conf as it was, no rule of the kernel taken away (" + k.calls + ")",
                Files.readString(SiteLimits.rctlConf).equals(conf) && k.calls.stream().noneMatch(c -> c.startsWith("-r ")));
        JSONObject unread = SiteLimits.status();
        check("  status: the sites and their rules not known (null), never 0 (" + unread + ")", unread.isNull("sites") && unread.isNull("rules"));
        SiteLimits.sites = () -> users;
        k.ncpu = "sysctl: unknown oid 'hw.ncpu'";
        k.calls.clear();
        SiteLimits.ensure();
        check("  hw.ncpu not read: rctl.conf as it was (never half of one processor), no rule changed (" + k.calls + ")",
                Files.readString(SiteLimits.rctlConf).equals(conf) && k.calls.stream().noneMatch(c -> c.startsWith("-r ") || c.startsWith("-a ")));
        JSONObject noCpu = SiteLimits.status();
        check("  status: the processors and the share not known (null)", noCpu.isNull("processors") && noCpu.isNull("cpuPercent") && noCpu.getInt("sites") == 1);
        check("  processors: \"4\" is 4; \"\", \"0\", text, -1", (k.ncpu = "4") != null && SiteLimits.processors() == 4
                && (k.ncpu = "") != null && SiteLimits.processors() == -1 && (k.ncpu = "0") != null && SiteLimits.processors() == -1);
        k.ncpu = "4";
        k.rctlFails = true;
        check("  rctl -n failing: the rules in force not known (null), never 0", SiteLimits.status().isNull("rules"));
        k.rctlFails = false;
        k.racct = "0";
    }

    static void persistent() throws Exception {
        System.out.println("\n== 5. No persistent MySQL connection in PHP ==");
        check("the panel's PHP file (read after php.ini) says Off", PhpIsolation.LINES.contains("mysqli.allow_persistent = Off"));
        // Since PHP-JAILS.md stage 7 the installer puts no PHP on the server: the panel's php.ini is the jails' own.
        check("  and the panel's own php.ini for the jails too (the installer writes none any more)", PhpJails.panelIni("UTC").contains("mysqli.allow_persistent = Off\n")
                && !PhpJails.panelIni("UTC").contains("mysqli.allow_persistent = On") && !new org.daemoxcp.web.scripts.NginxScript().getScriptContent().contains("php.ini"));
    }
}
