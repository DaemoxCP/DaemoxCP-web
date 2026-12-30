package org.daemoxcp.web.system;

import org.daemoxcp.web.util.FileText;
import org.daemoxcp.web.util.Shell;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * No site takes the whole machine: each site's user at most {@value #MAX_PROCESSES} processes and half of the
 * machine's processors, with rctl(8) (29/11/2026, security review, M7, the owner's decision).
 *
 * <p>Measured on the VM before: a site's user started 313 processes (only kern.maxprocperuid, 8499, above it), and
 * four busy loops of its own took the four processors. PHP keeps a request's memory (memory_limit) and the pool its
 * children (pm.max_children, SiteUser); nothing kept the user as a whole.
 *
 * <p>rctl needs the kernel's resource accounting: FreeBSD 15.1's GENERIC has it but off ("RACCT/RCTL present, but
 * disabled; enable using kern.racct.enable=1 tunable", rctl(4)), and a loader tunable is read only at boot. So:
 * <ul>
 *   <li>{@code kern.racct.enable="1"} in a file of the panel's, {@code /boot/loader.conf.d/<panel>.conf}: the loader
 *       reads that folder after /boot/loader.conf (loader_conf_dirs, /boot/defaults/loader.conf), and
 *       /boot/loader.conf.local, read last, can still say otherwise; the administrator's loader.conf is untouched;</li>
 *   <li>the rules in a block of the panel's in /etc/rctl.conf, which FreeBSD loads at every boot (rctl_enable="YES" and
 *       rctl_rules are its defaults): {@code user:<uid>:maxproc:deny=100} and {@code user:<uid>:pcpu:deny=<n>}, by uid
 *       (a uid needs no lookup at boot), the user's name in the line's comment; the file's other lines stay;</li>
 *   <li>while the accounting is on, the rules in the kernel at once, at every start and when a site gets its user;
 *       until the next restart the Server page says the limits wait for it (the restart card is right above).</li>
 * </ul>
 * pcpu with deny slows a user down past its share (rctl's racct throttling), it kills nothing; maxproc with deny makes
 * fork(2) fail for that user only.
 */
public final class SiteLimits {

    private static final Logger LOGGER = Logger.getLogger(SiteLimits.class.getName());

    private SiteLimits() {}

    /** At most this many processes for each site's user. */
    public static final int MAX_PROCESSES = 100;

    /** Half of the machine's processors, in percent of one processor (rctl's pcpu), never under half of one. Pure. */
    public static int cpuPercent(int processors) {
        return Math.max(50, processors * 50);
    }

    static Path loaderFile = Path.of("/boot/loader.conf.d", Product.SLUG + ".conf");
    static Path rctlConf = Path.of("/etc/rctl.conf");
    static Path rctlProgram = Path.of("/usr/bin/rctl");
    static final String TUNABLE = "kern.racct.enable";

    static final List<String> LOADER_LINES = List.of(
            "# Written by " + Product.NAME + ": the kernel's resource accounting, for the limits of each site (rctl, /etc/rctl.conf).",
            "# Read after /boot/loader.conf; /boot/loader.conf.local can still say otherwise.",
            TUNABLE + "=\"1\"");

    static final String BEGIN = "# --- " + Product.NAME + ": the limits of each site's user ---";
    /** The block's first line up to version 1.0.6. */
    static final String BEGAN = "# --- " + Product.NAME + ": the limits of each site's user (the panel rewrites this block) ---";
    static final String END = "# --- end of " + Product.NAME + "'s limits ---";
    private static final Pattern RULE_UID = Pattern.compile("^user:([0-9]{1,10}):");

    /** The kernel's running value and the commands; a test answers for them. */
    static Function<String, String> sysctl = name -> Shell.run(Duration.ofSeconds(10), "/sbin/sysctl", "-n", name).outputTrim();
    static Function<List<String>, Shell.Result> rctl = args -> {
        List<String> cmd = new ArrayList<>(List.of("/usr/bin/rctl"));
        cmd.addAll(args);
        return Shell.run(Duration.ofSeconds(15), cmd.toArray(String[]::new));
    };

    /** One user's rules. Pure. */
    static List<String> rules(int uid, int processors) {
        return List.of("user:" + uid + ":maxproc:deny=" + MAX_PROCESSES, "user:" + uid + ":pcpu:deny=" + cpuPercent(processors));
    }

    /** rctl.conf with the panel's block for these users (uid -> name), the other lines as they are. Pure. */
    static String withBlock(String current, SortedMap<Integer, String> users, int processors) {
        if (users.isEmpty()) return with(current, null);
        String others = with(current, null);
        StringBuilder b = new StringBuilder();
        for (Map.Entry<Integer, String> u : users.entrySet())
            for (String r : rules(u.getKey(), processors)) {
                // A limit of somebody's own for the same user and the same thing, outside the block: theirs is the one that counts
                String what = r.split(":")[2];
                if (others.lines().anyMatch(l -> l.strip().startsWith("user:" + u.getKey() + ":" + what + ":") || l.strip().startsWith("user:" + u.getValue() + ":" + what + ":"))) continue;
                b.append(r).append(" # ").append(u.getValue()).append('\n');
            }
        return with(current, b.toString());
    }

    /** The uids of the panel's block in a rctl.conf. Pure. */
    static SortedSet<Integer> blockUids(String text) {
        SortedSet<Integer> out = new TreeSet<>();
        boolean inBlock = false;
        for (String l : (text == null ? "" : text).split("\n")) {
            if (l.equals(BEGIN) || l.equals(BEGAN)) { inBlock = true; continue; }
            if (l.equals(END)) { inBlock = false; continue; }
            Matcher m = RULE_UID.matcher(l);
            if (inBlock && m.find()) out.add(Integer.parseInt(m.group(1)));
        }
        return out;
    }

    /** The sites' users now; a test answers for them. */
    static java.util.function.Supplier<SortedMap<Integer, String>> sites = SiteLimits::siteUsers;

    /** The sites' users now: uid -> name (the users the panel made for the sites); null when /etc/passwd was not read. */
    static SortedMap<Integer, String> siteUsers() {
        SortedMap<Integer, String> out = new TreeMap<>();
        List<SiteUser.User> all = SiteUser.allUsers();
        if (all == null) return null;
        Map<String, String> sites = SiteUser.sitesByUser(all);
        for (SiteUser.User u : all)
            if (sites.containsKey(u.name()) && u.uid() >= 1000) out.put(u.uid(), u.name());
        return out;
    }

    /**
     * The processors (hw.ncpu), or -1 when sysctl did not say: until 18/12/2026 that was 1, and every site's limit was
     * written as half a processor, on any machine.
     */
    static int processors() {
        String n = sysctl.apply("hw.ncpu");
        return n != null && n.matches("[1-9][0-9]{0,4}") ? Integer.parseInt(n) : -1;
    }

    /** True if the kernel accounts resources now (kern.racct.enable is 1). */
    static boolean accountingOn() {
        return "1".equals(sysctl.apply(TUNABLE));
    }

    /** Whether the loader turns the accounting on at the next start: by the panel's file, or by the administrator's own. */
    static boolean accountingWritten() {
        try {
            for (Path f : List.of(loaderFile, loaderFile.getParent().resolveSibling("loader.conf"))) {
                String text = HandEdits.text(f), said = text == null ? null : SysctlConf.value(text, TUNABLE);
                if (said != null) return said.equals("1");
            }
        } catch (IOException ignored) { /* not read: not said to be written */ }
        return false;
    }

    /** The kernel's accounting, on: the panel's own file, but where loader.conf turns it on already, or off, which is shown. */
    static HandEdits.Place accounting() {
        String said = saidElsewhere();
        if (said != null && !said.isEmpty() && !said.equals("1")) {
            Path conf = loaderFile.getParent().resolveSibling("loader.conf");
            return HandEdits.Place.part("accounting", conf, () -> Files.exists(loaderFile) ? LOADED : TUNABLE + "=" + said, () -> LOADED, () -> {})
                    .in(conf.toString(), loaderFile).before(SiteLimits::turnOn);
        }
        return HandEdits.Place.whole("accounting", loaderFile, () -> "1".equals(saidElsewhere()) ? null : String.join("\n", LOADER_LINES) + "\n", () -> {
            if (saidElsewhere() == null) turnOn();
        }).before(SiteLimits::turnOn).since(Redrawn.BEFORE);
    }

    private static final String LOADED = TUNABLE + "=1";

    private static void turnOn() {
        try {
            if (LOADER_LINES.equals(Files.isRegularFile(loaderFile) ? FileText.lines(loaderFile) : null)) return;
            Files.createDirectories(loaderFile.getParent());
            AtomicReplace.textKeepingRights(loaderFile, String.join("\n", LOADER_LINES) + "\n", "rw-r--r--");
        } catch (IOException e) {
            LOGGER.log(org.daemoxcp.web.util.LinkTarget.level(e), "[SiteLimits] " + loaderFile + " not written: " + e.getMessage());
        }
    }

    /** What loader.conf says of the accounting, when the panel has no file for it: the administrator's word, to which the panel adds nothing by itself. */
    private static String saidElsewhere() {
        try {
            String text = HandEdits.text(loaderFile.getParent().resolveSibling("loader.conf"));
            return Files.exists(loaderFile, LinkOption.NOFOLLOW_LINKS) || text == null ? null : SysctlConf.value(text, TUNABLE);
        } catch (IOException e) {
            return "";
        }
    }

    /** The panel's block in rctl.conf, with the lines of each site's user. */
    private static Redrawn.File limits(SortedMap<Integer, String> users, int processors) {
        return new Redrawn.File("site-limits", rctlConf.toString(), rctlConf, () -> block(HandEdits.text(rctlConf)), () -> block(withBlock(HandEdits.text(rctlConf), users, processors)), text -> {
            String next = with(HandEdits.text(rctlConf), text);
            AtomicReplace.textKeepingRights(rctlConf, next, "rw-r--r--");
            return true;
        });
    }

    static List<HandEdits.Place> places() {
        List<HandEdits.Place> out = new ArrayList<>(List.of(accounting()));
        SortedMap<Integer, String> users = sites.get();
        int processors = processors();
        if (users != null && processors > 0) out.add(Redrawn.place(limits(users, processors)));
        return out;
    }

    /**
     * What is between the block's two lines; null when there is no block. A panel up to 1.0.6 does not know today's first line: going back
     * to it puts its own block after today's. Of today's only what the other does not say counts then, for the users it still has. Pure.
     */
    static String block(String text) {
        if (text == null) return null;
        List<String> today = new ArrayList<>(), before = new ArrayList<>(), in = null;
        boolean any = false, older = false;
        for (String l : text.split("\n", -1)) {
            if (l.equals(BEGIN) || l.equals(BEGAN)) {
                any = true;
                older |= l.equals(BEGAN);
                in = l.equals(BEGIN) ? today : before;
                continue;
            }
            if (l.equals(END)) in = null;
            if (in != null) in.add(l);
        }
        if (older) today.removeIf(l -> {
            Matcher m = RULE_UID.matcher(l);
            return before.contains(l) || m.find() && before.stream().noneMatch(b -> b.startsWith(m.group()));
        });
        today.addAll(before);
        return any ? String.join("\n", today) + "\n" : null;
    }

    /** The file with that text in the panel's block, or without the block (null); its other lines as they were. Pure. */
    static String with(String current, String block) {
        List<String> kept = new ArrayList<>();
        boolean inBlock = false;
        for (String l : (current == null ? "" : current).split("\n", -1)) {
            if (l.equals(BEGIN) || l.equals(BEGAN)) { inBlock = true; continue; }
            if (inBlock) { if (l.equals(END)) inBlock = false; continue; }
            kept.add(l);
        }
        while (!kept.isEmpty() && kept.get(kept.size() - 1).isEmpty()) kept.remove(kept.size() - 1);
        StringBuilder b = new StringBuilder();
        for (String l : kept) b.append(l).append('\n');
        if (block == null) return b.toString();
        if (b.length() > 0) b.append('\n');
        return b.append(BEGIN).append('\n').append(block).append(END).append('\n').toString();
    }

    /** The rules rctl.conf gives the sites' users for what the panel limits, wherever in the file: those the kernel is to have. Pure. */
    static java.util.Set<String> written(String text, SortedMap<Integer, String> users) {
        java.util.Set<String> out = new java.util.HashSet<>();
        for (String l : (text == null ? "" : text).split("\n")) {
            String rule = l.replaceFirst("#.*$", "").strip();
            Matcher m = RULE_UID.matcher(rule);
            if (m.find() && users.containsKey(Integer.parseInt(m.group(1))) && LIMITED.contains(rule.split(":").length > 2 ? rule.split(":")[2] : "")) out.add(rule);
        }
        return out;
    }

    /** What the panel limits; any other rule of a site's user is somebody's, and stays. */
    private static final List<String> LIMITED = List.of("maxproc", "pcpu");

    /** At every start (RootPartStart.bootRepairs) and when a site gets its user, as root. */
    public static synchronized void ensure() {
        try {
            if (!Files.isExecutable(rctlProgram)) return;
            List<String> done = new ArrayList<>();
            if (HandEdits.tend(accounting())) done.add(loaderFile + " written (" + TUNABLE + "=1 at the next restart)");
            SortedMap<Integer, String> users = sites.get();
            int processors = processors();
            // What is not read is never "nothing": with no site users or one processor the limits would be written wrong,
            // or every site's taken away. Left as they are, said.
            if (users == null || processors < 0) {
                LOGGER.warning("[SiteLimits] " + (users == null ? "/etc/passwd" : "hw.ncpu") + " not read: the sites' limits left as they are");
                if (!done.isEmpty()) LOGGER.info("[SiteLimits] DONE: " + String.join("; ", done));
                return;
            }
            String before = HandEdits.text(rctlConf);
            if (Redrawn.tend(limits(users, processors))) {
                done.add(rctlConf + ": site users " + users.size() + ", each at most " + MAX_PROCESSES + " processes and "
                        + cpuPercent(processors) + "% of a processor");
            }
            if (accountingOn()) done.addAll(applyToKernel(blockUids(before), users, written(HandEdits.text(rctlConf), users)));
            // Said with what was written, not at every start while the restart is awaited: a second start is silent.
            else if (!users.isEmpty() && !done.isEmpty()) done.add("the kernel does not account resources yet: the limits apply after the next restart");
            if (!done.isEmpty()) LOGGER.info("[SiteLimits] DONE: " + String.join("; ", done));
        } catch (Throwable t) {
            LOGGER.warning("[SiteLimits] not applied: " + t.getMessage());
        }
    }

    /**
     * The rules in the kernel, only where they differ from what they must be (rctl -n): a former site's taken away, a
     * site's missing or different set. Nothing when they agree: the second start says nothing.
     */
    static List<String> applyToKernel(SortedSet<Integer> previous, SortedMap<Integer, String> users, java.util.Set<String> wanted) {
        SortedSet<Integer> touched = new TreeSet<>(previous);
        touched.addAll(users.keySet());
        java.util.Set<String> now = new java.util.HashSet<>();
        for (String l : rctl.apply(List.of("-n")).outputTrim().split("\n")) {
            Matcher m = RULE_UID.matcher(l.trim());
            if (m.find() && touched.contains(Integer.parseInt(m.group(1))) && LIMITED.contains(l.trim().split(":")[2])) now.add(l.trim());
        }
        int removed = 0, set = 0, failed = 0;
        for (String r : new TreeSet<>(now)) {
            if (wanted.contains(r)) continue;
            String[] f = r.split(":");
            // user:<uid>:<resource>: every rule of that resource for that user goes (the panel's own users only).
            if (rctl.apply(List.of("-r", f[0] + ":" + f[1] + ":" + f[2])).success()) removed++;
            now.removeIf(x -> x.startsWith(f[0] + ":" + f[1] + ":" + f[2] + ":"));
        }
        for (String r : new TreeSet<>(wanted)) {
            if (now.contains(r)) continue;
            if (rctl.apply(List.of("-a", r)).success()) set++;
            else failed++;
        }
        List<String> done = new ArrayList<>();
        if (removed > 0 || set > 0 || failed > 0)
            done.add("in the kernel: " + set + " rules set, " + removed + " taken away" + (failed > 0 ? ", " + failed + " NOT accepted by rctl" : ""));
        return done;
    }

    /** For the Server page: whether the limits are on, written and waiting for a restart, or neither. */
    public static JSONObject status() {
        int processors = processors();
        boolean on = accountingOn(), written = accountingWritten();
        SortedMap<Integer, String> users = sites.get();
        // Each count JSON's null when not read (the page shows -): never 0 sites, 0 rules or half of one processor.
        Object inForce = 0;
        if (on) {
            Shell.Result listed = rctl.apply(List.of("-n"));
            if (!listed.success() || users == null) inForce = JSONObject.NULL;
            else {
                int n = 0;
                for (String l : listed.outputTrim().split("\n")) {
                    Matcher m = RULE_UID.matcher(l.trim());
                    if (m.find() && users.containsKey(Integer.parseInt(m.group(1)))) n++;
                }
                inForce = n;
            }
        }
        return new JSONObject().put("success", true).put("accounting", on).put("tunable", written)
                .put("loaderFile", loaderFile.toString()).put("sites", users == null ? JSONObject.NULL : (Object) users.size()).put("rules", inForce)
                .put("maxProcesses", MAX_PROCESSES).put("cpuPercent", processors < 0 ? JSONObject.NULL : (Object) cpuPercent(processors))
                .put("processors", processors < 0 ? JSONObject.NULL : (Object) processors)
                .put("waitingForRestart", written && !on);
    }
}
