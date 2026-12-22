package org.daemoxcp.web.system;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The guard against those who try credentials in bursts: fail2ban reading
 * {@link AuthLog} and having pf block the insistent addresses.
 *
 * <p>The panel opens on a public port and its login page has no limit
 * beyond the application ones: five attempts per code, and nothing else. Whoever tries
 * forever is not stopped by anything, and trying costs nothing. fail2ban was neither
 * installed nor named in a single line of this panel.
 *
 * <p>For the block to really happen <strong>four things together</strong> are needed, and it
 * takes only one of them missing for everything to look fine while nothing happens:
 * <ol>
 *   <li>the package installed and the service on;</li>
 *   <li>the <em>filter</em>, which says which lines of {@link AuthLog} are a failure;</li>
 *   <li>the <em>jail</em>, which says which file to read, how many times and for how long
 *       to block;</li>
 *   <li><em>pf on</em> with {@code anchor "f2b/*"} in {@code /etc/pf.conf}: the pf action of
 *       fail2ban puts its rules in that anchor, and an anchor that pf.conf does not name is
 *       never looked at. Without this line fail2ban records the block, says it did it,
 *       and the packet gets through anyway.</li>
 * </ol>
 * That is why {@link #status()} measures all four of them separately instead of saying
 * "installed": "installed" is not "protected".
 *
 * <p>With pf one goes carefully, because a wrong pf.conf locks out even whoever wrote it.
 * Two distinct cases:
 * <ul>
 *   <li><strong>pf.conf is not there</strong>: the panel writes it, and it contains only the
 *       anchor. A pf without block rules lets everything through: it cannot lock anyone out,
 *       and from that moment the fail2ban blocks apply. Here pf can be turned on.</li>
 *   <li><strong>pf.conf is already there</strong>: only the anchor is added, after a copy and
 *       after {@code pfctl -nf} on a temporary file; if pf is running it is applied. If pf is
 *       off it is <strong>not</strong> turned on: those rules were written by someone else and
 *       nobody here knows what they block.</li>
 * </ul>
 *
 * <p>Nothing that is already there gets overwritten: filter, jail and pf.conf are touched only
 * if the part that is needed is missing. Whoever adjusted the parameters by hand keeps them.
 */
public final class Fail2ban {

    private static final java.util.logging.Logger LOGGER = java.util.logging.Logger.getLogger(Fail2ban.class.getName());

    private Fail2ban() {}

    /** The name of the jail, of the filter and of the pf anchor: a single word, the same everywhere. */
    public static final String JAIL = Product.SLUG + "-auth";

    public static final String ETC = "/usr/local/etc/fail2ban";
    public static final String FILTER = ETC + "/filter.d/" + JAIL + ".conf";
    /** The action that hands the banned addresses to the panel itself (BannedAddresses): pf alone does not see them behind Cloudflare. */
    public static final String PANEL_ACTION = Product.SLUG + "-panel";
    public static final String ACTION = ETC + "/action.d/" + PANEL_ACTION + ".conf";
    public static final String JAIL_LOCAL = ETC + "/jail.local";
    public static final String CLIENT = "/usr/local/bin/fail2ban-client";
    public static final String PF_CONF = "/etc/pf.conf";
    static final String NEWSYSLOG = "/usr/local/etc/newsyslog.conf.d/" + JAIL + ".conf";
    /** The line that makes pf look at the fail2ban rules. */
    public static final String PF_ANCHOR = "anchor \"f2b/*\"";
    /** The package: the origin, not the name, which carries the Python version in front. */
    public static final String ORIGIN = "security/py-fail2ban";

    /** Variables only so that the tests do not write to the real system. */
    static Path filter = Paths.get(FILTER);
    static Path action = Paths.get(ACTION);
    static Path jailLocal = Paths.get(JAIL_LOCAL);
    static Path pfConf = Paths.get(PF_CONF);
    static Path newsyslog = Paths.get(NEWSYSLOG);

    // ---------- commands ----------

    private static PackagePlan.Result sh(String command, int seconds) {
        return PackagePlan.run(command, seconds);
    }

    private static boolean ok(String command, int seconds) {
        return sh(command, seconds).succeeded();
    }

    /**
     * jail.local as it must be, the panel's jail at its end, the rest as it is; null when it is to be left as it is: the
     * jail already there, or the file not read ({@code now} null). The whole file written again, not appended to: a stop
     * half way left half a section, and fail2ban refused the file, every jail with it (until 18/12/2026).
     */
    static String withPanelJail(String now) {
        if (now == null || now.contains("[" + JAIL + "]")) return null;
        return now + (now.isEmpty() ? "" : now.endsWith("\n") ? "\n" : "\n\n") + jailText();
    }

    /**
     * The addresses fail2ban bans in the panel's jail, from its client's answer; null when that is not fail2ban's list
     * (the client failed, or did not answer yet after a restart). Until 18/12/2026 such an answer was "nobody", and the
     * panel's list was emptied.
     */
    static List<String> bannedNow(PackagePlan.Result status) {
        if (status == null || !status.succeeded() || !status.output().contains("Banned IP list:")) return null;
        return ipList(status.output());
    }

    /** What is said of a file that exists and could not be read. */
    static final String NOT_READ = "could not be read (not UTF-8?): not touched";

    private static String out(String command, int seconds) {
        return sh(command, seconds).output().trim();
    }

    /**
     * Is pf really filtering?
     *
     * <p>It is not enough for {@code pfctl} to answer: with the module loaded and pf disabled
     * {@code pfctl -s info} exits 0 all the same and prints "Status: Disabled". Asking only
     * whether the command succeeds means writing "pf on" next to a firewall that is off.
     */
    static boolean pfActive() {
        return out("pfctl -s info 2>/dev/null", 15).contains("Status: Enabled");
    }

    // ---------- status ----------

    /**
     * What is there now. It only reads.
     *
     * <p>The four separate conditions, plus the verdict: {@code protected} is true only if
     * they all hold. It is the only entry that answers the real question, "is an attack stopped?".
     */
    public static JSONObject status() {
        JSONObject r = new JSONObject();
        try {
            String pkg = out("pkg query %n-%v " + ORIGIN + " 2>/dev/null", 30);
            boolean installed = !pkg.isEmpty();
            String enabled = out("sysrc -n fail2ban_enable 2>/dev/null", 20);
            boolean on = "YES".equalsIgnoreCase(enabled) || "TRUE".equalsIgnoreCase(enabled)
                    || "ON".equalsIgnoreCase(enabled) || "1".equals(enabled);
            boolean running = ok("service fail2ban status", 20);

            boolean hasFilter = Files.isRegularFile(filter);
            String jail = Files.isRegularFile(jailLocal) ? read(jailLocal) : "";
            boolean hasJail = jail != null && jail.contains("[" + JAIL + "]");
            boolean hasAuthLog = Files.isRegularFile(Paths.get(AuthLog.FILE));

            boolean pfOn = pfActive();
            String rules = Files.isRegularFile(pfConf) ? read(pfConf) : "";
            boolean anchor = rules != null && hasAnchor(rules);
            // The test that really counts: does pf, right now, have the anchor loaded? A correct
            // pf.conf that was not reloaded is a line in a file, not a rule in memory.
            boolean anchorLoaded = pfOn && out("pfctl -sr 2>/dev/null", 15).contains("f2b");

            // Who is blocked at this moment, according to fail2ban.
            // Null when fail2ban's client did not give its list (the page says not read, its answer beside): until
            // 18/12/2026 that was "nobody".
            JSONArray banned = new JSONArray();
            String state = "";
            if (running && Files.isExecutable(Paths.get(CLIENT))) {
                PackagePlan.Result answer = sh(CLIENT + " status " + JAIL + " 2>&1", 30);
                state = answer.output().trim();
                List<String> now = bannedNow(answer);
                if (now == null) banned = null;
                else for (String ip : now) banned.put(ip);
            }

            boolean guarded = installed && on && running && hasFilter && hasJail
                    && hasAuthLog && pfOn && anchorLoaded;

            return r.put("success", true)
                    .put("installed", installed).put("package", pkg)
                    .put("enabled", on).put("enabledValue", enabled)
                    .put("running", running)
                    .put("filter", hasFilter).put("filterPath", FILTER)
                    .put("jail", hasJail).put("jailPath", JAIL_LOCAL).put("jailName", JAIL)
                    .put("log", hasAuthLog).put("logPath", AuthLog.FILE)
                    .put("pfRunning", pfOn).put("pfConf", PF_CONF)
                    .put("pfAnchorInFile", anchor).put("pfAnchorLoaded", anchorLoaded)
                    .put("banned", banned == null ? JSONObject.NULL : banned).put("jailStatus", state)
                    // Behind Cloudflare the panel refuses the banned addresses itself (BannedAddresses).
                    .put("panelAction", Files.isRegularFile(action) && jail != null && jail.contains(PANEL_ACTION))
                    .put("protected", guarded)
                    .put("missing", missing(installed, on, running, hasFilter, hasJail,
                            hasAuthLog, pfOn, anchorLoaded));
        } catch (Exception e) {
            return new JSONObject().put("success", false).put("error", String.valueOf(e.getMessage()));
        }
    }

    /** Which of the conditions are missing, with their name: the page shows them one by one. */
    private static JSONArray missing(boolean installed, boolean on, boolean running,
                                      boolean hasFilter, boolean hasJail, boolean hasAuthLog,
                                      boolean pfOn, boolean anchor) {
        JSONArray m = new JSONArray();
        if (!installed) m.put("package");
        if (!on) m.put("enabled");
        if (!running) m.put("running");
        if (!hasFilter) m.put("filter");
        if (!hasJail) m.put("jail");
        if (!hasAuthLog) m.put("log");
        if (!pfOn) m.put("pfRunning");
        if (!anchor) m.put("pfAnchor");
        return m;
    }

    /** The fail2ban anchor, in any one of the forms that pf accepts, outside comments. */
    public static boolean hasAnchor(String pfConfText) {
        if (pfConfText == null) return false;
        for (String line : pfConfText.split("\n")) {
            String s = line.trim();
            if (s.startsWith("#")) continue;
            if (s.matches("^anchor\\s+\"?f2b(/\\*)?\"?.*")) return true;
        }
        return false;
    }

    /** The blocked addresses, from the "Banned IP list:" line of fail2ban-client. */
    static List<String> ipList(String statusOutput) {
        List<String> r = new ArrayList<>();
        if (statusOutput == null) return r;
        for (String line : statusOutput.split("\n")) {
            int k = line.indexOf("Banned IP list:");
            if (k < 0) continue;
            for (String ip : line.substring(k + "Banned IP list:".length()).trim().split("\\s+"))
                if (!ip.isBlank()) r.add(ip);
        }
        return r;
    }

    /**
     * A file's text, or null when it could not be read (one that is not UTF-8, say). Until 18/12/2026 it was "" then,
     * and a jail.local or a pf.conf that could not be read was written again with the panel's part alone: the
     * administrator's jails, or every rule of pf, gone (what is not read is never "nothing", DaemoxCP Mail's pull request
     * 354).
     */
    static String read(Path p) {
        try {
            return Files.readString(p, StandardCharsets.UTF_8);
        } catch (Exception e) {
            LOGGER.warning("" + p + " not read: " + e.getClass().getSimpleName());
            return null;
        }
    }

    // ---------- install ----------

    /**
     * Sets up the guard. With {@code run=false} it only says what it would do.
     *
     * <p>It can be run again as many times as you like: every step first looks at how things
     * stand and does not touch what is already there.
     */
    public static JSONObject install(boolean run) {
        JSONObject r = new JSONObject();
        JSONArray steps = new JSONArray();
        try {
            JSONObject before = status();
            r.put("before", before).put("filterText", filterText()).put("jailText", jailText());

            if (!run) {
                String why = before.optBoolean("installed") ? null : PackageOrder.notInstallable(List.of(ORIGIN));
                if (why != null) return r.put("success", false).put("done", false).put("steps", steps).put("error", why);
                if (!before.optBoolean("installed")) steps.put("pkg install -y " + ORIGIN);
                if (!before.optBoolean("filter")) steps.put("write " + FILTER);
                if (!before.optBoolean("jail")) steps.put("append [" + JAIL + "] to " + JAIL_LOCAL);
                if (!before.optBoolean("log")) steps.put("create " + AuthLog.FILE);
                if (!before.optBoolean("pfAnchorInFile")) steps.put(Files.exists(pfConf) ? "add " + PF_ANCHOR + " to " + PF_CONF
                        : "write " + PF_CONF + " (only what is needed gets in, fail2ban's anchor included) and turn pf on");
                if (!before.optBoolean("pfRunning")) steps.put("sysrc pf_enable=YES; service pf start"
                        + (Files.exists(pfConf) ? " (only if this panel wrote " + PF_CONF + ")" : ""));
                if (!before.optBoolean("enabled")) steps.put("sysrc fail2ban_enable=YES");
                if (!before.optBoolean("running")) steps.put("service fail2ban start");
                return r.put("success", true).put("done", false).put("steps", steps);
            }

            // 1. The package. The origin instead of the name: py311-fail2ban becomes py312-fail2ban
            //    when the default Python changes, and a hardwired name stops existing.
            if (!before.optBoolean("installed")) {
                // With the protected packages it uses (sqlite3, for its Python) unlocked meanwhile. Until 22/12/2026 pkg put
                // another package in their place, the two had the same files, and the installation stopped halfway.
                PackagePlan.Result[] did = new PackagePlan.Result[1];
                String why = PackageOrder.installing(List.of(ORIGIN), n -> false, "fail2ban", l -> { },
                        () -> did[0] = sh("pkg install -y " + ORIGIN + " 2>&1", 600));
                if (why != null) return r.put("success", false).put("done", false).put("steps", steps).put("error", why);
                PackagePlan.Result e = did[0];
                steps.put(step("package", e.succeeded(), e.output()));
                if (!e.succeeded())
                    return r.put("success", false).put("done", true).put("steps", steps)
                            .put("error", "fail2ban not installed: " + tail(e.output()));
            }

            // 2. The log that fail2ban reads: it must exist BEFORE the jail, otherwise
            //    fail2ban starts, does not find the file and leaves the jail dead.
            AuthLog.retry();
            AuthLog.write("SETUP", "0.0.0.0", "fail2ban=install");
            steps.put(step("log", Files.isRegularFile(Paths.get(AuthLog.FILE)), AuthLog.FILE));

            // 3. Filter and jail: only if missing.
            boolean changed = false;
            if (!Files.isRegularFile(filter)) {
                Files.createDirectories(filter.getParent());
                AtomicReplace.textKeepingRights(filter, filterText(), "rw-r--r--");
                perms(filter, "rw-r--r--");
                changed = true;
                steps.put(step("filter", true, FILTER));
            } else steps.put(step("filter", true, FILTER + " (already there, untouched)"));

            if (!Files.isRegularFile(action) || !actionText().equals(read(action))) {
                Files.createDirectories(action.getParent());
                AtomicReplace.textKeepingRights(action, actionText(), "rw-r--r--");
                perms(action, "rw-r--r--");
                changed = true;
                steps.put(step("action", true, ACTION));
            }
            String jail = Files.isRegularFile(jailLocal) ? read(jailLocal) : "";
            String withJail = withPanelJail(jail);
            if (jail == null) {
                steps.put(step("jail", false, JAIL_LOCAL + " " + NOT_READ));
            } else if (withJail != null) {
                Files.createDirectories(jailLocal.getParent());
                AtomicReplace.textKeepingRights(jailLocal, withJail, "rw-r--r--");
                perms(jailLocal, "rw-r--r--");
                changed = true;
                steps.put(step("jail", true, JAIL_LOCAL));
            } else steps.put(step("jail", true, JAIL_LOCAL + " (already there, untouched)"));

            // 4. The log rotation (r19): without it, the log grows forever.
            //    The directory /usr/local/etc/newsyslog.conf.d does not exist on FreeBSD 15 until
            //    someone creates it, but /etc/newsyslog.conf already includes it: skipping when
            //    it is missing (as the first version of this step did) means rotating
            //    nothing on a freshly installed machine, that is, exactly in the normal case.
            if (!Files.isRegularFile(newsyslog)) {
                Files.createDirectories(newsyslog.getParent());
                AtomicReplace.text(newsyslog,
                        "# " + AuthLog.FILE + ": written by the panel, read by fail2ban\n"
                        + AuthLog.FILE + "\troot:wheel\t640\t7\t1024\t*\tJC\n", "rw-r--r--");
                PackagePlan.Result probe = sh("newsyslog -nv 2>&1 | grep -F " + AuthLog.FILE, 30);
                steps.put(step("newsyslog", probe.succeeded(),
                        probe.succeeded() ? NEWSYSLOG + ": " + tail(probe.output())
                                         : "newsyslog does not see " + AuthLog.FILE + ": " + tail(probe.output())));
            }

            // 5. pf: the anchor, and turning it on only when one can vouch for what it blocks.
            steps.put(pf());

            // 6. The service.
            boolean on = ok("sysrc fail2ban_enable=YES", 30);
            steps.put(step("enabled", on, "sysrc fail2ban_enable=YES"));
            PackagePlan.Result start = ok("service fail2ban status", 20)
                    ? (changed ? sh("service fail2ban restart 2>&1", 60)
                                : new PackagePlan.Result("already running", 0))
                    : sh("service fail2ban start 2>&1", 60);
            steps.put(step("running", start.succeeded(), tail(start.output())));

            JSONObject after = status();
            return r.put("success", after.optBoolean("protected")).put("done", true)
                    .put("steps", steps).put("after", after)
                    .put("error", after.optBoolean("protected") ? ""
                            : "fail2ban is set up but not protecting yet, missing: " + after.optJSONArray("missing"));
        } catch (Exception e) {
            return r.put("success", false).put("done", run).put("steps", steps)
                    .put("error", String.valueOf(e.getMessage()));
        }
    }

    /**
     * The anchor in pf.conf, and pf on when it is safe to do so.
     *
     * <p>The file is tested with {@code pfctl -nf} on a copy before putting it in its place: a
     * pf.conf that pf rejects leaves the machine without a firewall at the next reboot.
     */
    static JSONObject pf() {
        try {
            if (!Files.isRegularFile(pfConf)) {
                // No pf.conf: the firewall is the panel's (PfPolicy), with this anchor in it. It writes the file,
                // turns pf on and checks that SSH and the panel are let in. Until 24/11/2026 this wrote a file with
                // the anchor only, and pf with no other rule let everything in.
                org.daemoxcp.web.security.PfPolicy.ensure();
                boolean on = pfActive();
                String written = Files.isRegularFile(pfConf) ? read(pfConf) : null;
                boolean anchor = written != null && hasAnchor(written);
                return step("pfAnchor", on && anchor, on && anchor
                        ? "pf on with the panel's rules (only what is needed gets in), fail2ban's anchor included"
                        : "pf was not set up: the reason is in panel.log ([PfPolicy])");
            }
            boolean existed = Files.isRegularFile(pfConf);
            String text = existed ? read(pfConf) : "";
            if (text == null) return step("pfAnchor", false, PF_CONF + " " + NOT_READ);
            boolean ours = !existed;

            if (!hasAnchor(text)) {
                String isNew = existed
                        ? text + (text.endsWith("\n") || text.isEmpty() ? "" : "\n")
                          + "\n# The fail2ban rules (jail " + JAIL + "): added by the panel.\n"
                          + PF_ANCHOR + "\n"
                        : org.daemoxcp.web.security.PfPolicy.FAIL2BAN_HEADER + "\n"
                          + "# There is no blocking rule: pf without rules lets everything through,\n"
                          + "# so this file locks nobody out. The only rules that count are the ones\n"
                          + "# fail2ban puts in the anchor.\n"
                          + PF_ANCHOR + "\n";

                // pfctl talks to the kernel through /dev/pf: without the module loaded not even
                // the syntax test starts ("Failed to open netlink"). Loading it applies no
                // rule and enables nothing: pf loaded but off does not look at the
                // traffic. At reboot rc.d takes care of it, since it has required_modules="pf".
                if (!ok("kldstat -q -m pf", 10)) sh("kldload pf 2>&1", 20);

                // One writer of pf.conf (PfConfFile, #320): checked by pfctl -nf, the one before copied aside, moved in
                // one step; if pf then refuses to load it, the one before goes back and is loaded. Until 18/12/2026
                // written in place, and a file pf refused stayed there for the next boot.
                org.daemoxcp.web.security.PfConfFile.Replaced replaced = org.daemoxcp.web.security.PfConfFile.replace(pfConf, isNew);
                if (!replaced.done())
                    return step("pfAnchor", false, "pfctl refused the file, nothing written: " + tail(replaced.refused()));
                String refusedLoad = org.daemoxcp.web.security.PfConfFile.loadOrPutBack(pfConf, text);
                if (refusedLoad != null)
                    return step("pfAnchor", false, "pf refused the file with the anchor, the one before is back and loaded: "
                            + tail(refusedLoad));
                if (pfActive())
                    return step("pfAnchor", true, "anchor in " + PF_CONF + ", pf reloaded");
            }

            boolean running = pfActive();
            if (running) {
                PackagePlan.Result reload = sh("pfctl -f " + PF_CONF + " 2>&1", 20);
                return step("pfAnchor", reload.succeeded(),
                        "anchor in " + PF_CONF + ", pf reloaded" + (reload.succeeded() ? "" : ": " + tail(reload.output())));
            }
            if (!ours)
                // pf.conf was written by someone else: turning pf on now would apply rules
                // that nobody here has read, and on the other side someone is using SSH.
                return step("pfAnchor", false, "anchor added to " + PF_CONF + ", but pf is off and this"
                        + " panel did not write that file: turn it on yourself with"
                        + " `sysrc pf_enable=YES && service pf start` once you have read the rules");

            ok("sysrc pf_enable=YES", 30);
            PackagePlan.Result start = sh("service pf start 2>&1", 30);
            boolean su = pfActive();
            return step("pfAnchor", su, su ? "pf started with the anchor only (nothing is blocked yet)"
                    : "pf did not start: " + tail(start.output()));
        } catch (Exception e) {
            return step("pfAnchor", false, String.valueOf(e.getMessage()));
        }
    }

    private static JSONObject step(String name, boolean ok, String detail) {
        return new JSONObject().put("step", name).put("ok", ok).put("detail", detail == null ? "" : detail);
    }

    private static String tail(String s) {
        if (s == null) return "";
        String t = s.trim();
        return t.length() <= 400 ? t : t.substring(t.length() - 400);
    }

    private static void perms(Path p, String mode) {
        try {
            Files.setPosixFilePermissions(p, PosixFilePermissions.fromString(mode));
        } catch (Exception ignored) {
            // File system without POSIX permissions: what is there stays.
        }
    }

    // ---------- i due file ----------

    /**
     * The filter.
     *
     * <p>The {@code failregex} must hold up for <strong>two</strong> forms of the same line,
     * because fail2ban, when the {@code datepattern} matches, removes the date from the line
     * before searching it, and when it does not match it leaves it. So the leading part is
     * optional: written for one form only, the filter counts nothing in half the cases and nobody
     * notices, because a filter that finds nothing looks the same as a system without
     * attacks. It is tested with {@code fail2ban-regex}, not deduced.
     */
    public static String filterText() {
        return "# Fail2ban filter for " + Product.NAME + " sign-ins (" + Product.WRITTEN + ").\n"
             + "#\n"
             + "# The panel writes lines like this to " + AuthLog.FILE + ":\n"
             + "#   2026-10-17T14:03:21Z [LOGIN_FAILURE] ip=203.0.113.9 method=passkey\n"
             + "#\n"
             + "# Test:  fail2ban-regex " + AuthLog.FILE + " " + FILTER + "\n"
             + "\n"
             + "[Definition]\n"
             + "\n"
             + "failregex = ^\\s*(?:\\S+\\s+)?\\[(?:" + AuthLog.LOGIN_FAILURE + "|"
                     + AuthLog.CODE_REQUEST_REFUSED + "|" + AuthLog.CSRF_FAILURE + ")\\] ip=<HOST>\n"
             + "\n"
             + "ignoreregex = ^\\s*(?:\\S+\\s+)?\\[" + AuthLog.LOGIN_SUCCESS + "\\]\n"
             + "\n"
             // %%z at the end matches the Z of UTC. Without it, the pattern stops one character
             // short and fail2ban recognizes NO date: it writes "Match without a
             // timestamp" for every line and uses the time at which it read it. Measured with
             // fail2ban-regex on the same log: 0 dates recognized without %%z, 57 with it.
             + "datepattern = ^%%Y-%%m-%%dT%%H:%%M:%%S%%z\n";
    }

    /**
     * The jail. Five attempts in ten minutes, one hour of blocking: the same five attempts
     * that the panel allows a code, so there is only one limit and it is easy to understand.
     */
    public static String jailText() {
        return "# " + Product.WRITTEN + " the first time. The values can be changed freely:\n"
             + "# as long as the section exists, the panel does not touch it again.\n"
             + "[" + JAIL + "]\n"
             + "enabled  = true\n"
             + "filter   = " + JAIL + "\n"
             + "logpath  = " + AuthLog.FILE + "\n"
             + "maxretry = 5\n"
             + "findtime = 600\n"
             + "bantime  = 3600\n"
             + "backend  = polling\n"
             + "# Never blocked, whatever it does: the machine itself.\n"
             + "ignoreip = 127.0.0.1/8 ::1\n"
             + "# actiontype=<allports>: ALL the ports are blocked, not only the panel's.\n"
             + "# Whoever was caught guessing the administration credentials has nothing\n"
             + "# to do on the other ports either. The price is that an hour of blocking\n"
             + "# takes SSH away too, from anyone: to limit it to the panel's port only,\n"
             + "# change this line to\n"
             + "#   action = pf[name=" + JAIL + ", port=\"2096\"]\n"
             + "# The second action hands the same addresses to the panel itself: when its name goes\n"
             + "# through Cloudflare's proxy, pf only sees Cloudflare's addresses (" + BannedAddresses.FILE + ").\n"
             + "action   = pf[name=" + JAIL + ", actiontype=<allports>]\n"
             + "           " + PANEL_ACTION + "\n";
    }

    /**
     * The action that keeps the banned addresses in {@link BannedAddresses#FILE}, for the panel (26/11/2026). fail2ban
     * calls it with the addresses it decides to block and to free; when it stops, its blocks end, here too.
     */
    public static String actionText() {
        String f = BannedAddresses.FILE;
        return "# " + Product.WRITTEN + ": the addresses the [" + JAIL + "] jail blocks, for the panel itself.\n"
             + "# Behind Cloudflare's proxy pf sees Cloudflare's addresses, never the visitor's: the panel\n"
             + "# refuses the visitor's (and its whole /64 for IPv6) by reading this list.\n"
             + "\n"
             + "[Definition]\n"
             + "actionstart = touch " + f + " && chmod 600 " + f + "\n"
             + "actionstop = : > " + f + "\n"
             + "actioncheck =\n"
             + "actionban = grep -qxF '<ip>' " + f + " || echo '<ip>' >> " + f + "\n"
             + "actionunban = grep -vxF '<ip>' " + f + " > " + f + ".tmp; mv " + f + ".tmp " + f + "; chmod 600 " + f + "\n"
             + "actionflush = : > " + f + "\n";
    }

    /**
     * The list the panel refuses, from fail2ban's own: at every start of the panel. fail2ban hands the action only
     * the addresses it bans from then on (measured: a reload that adds the action leaves out the addresses already
     * banned), so the ones banned before the action existed, or while the file was missing, are written here.
     */
    static void syncBanned() {
        try {
            String jail = Files.isRegularFile(jailLocal) ? read(jailLocal) : "";
            if (jail == null || !jail.contains(PANEL_ACTION)) return;
            // fail2ban's own answer, or the list as it was: until 18/12/2026 a client that did not answer (right after the
            // jail's restart, say) emptied the list, and behind Cloudflare the panel let in every address banned before.
            List<String> now = bannedNow(sh(CLIENT + " status " + JAIL + " 2>&1", 30));
            if (now == null) {
                LOGGER.warning("fail2ban did not say which addresses it bans: the panel's list kept as it was");
                return;
            }
            Path f = BannedAddresses.file;
            Files.createDirectories(f.getParent());
            Path tmp = f.resolveSibling(f.getFileName() + ".tmp");
            Files.deleteIfExists(tmp);
            Files.createFile(tmp, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            Files.writeString(tmp, now.isEmpty() ? "" : String.join("\n", now) + "\n", StandardCharsets.UTF_8);
            Files.move(tmp, f, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) {
            LOGGER.warning("the panel's list of banned addresses not written: " + e.getClass().getSimpleName());
        }
    }

    /**
     * The jail.local with the panel's action added to the panel's jail: a jail written before 26/11/2026 had pf's
     * only. The action goes as one more line of the jail's action, whatever that is; a jail with no action line of its
     * own, or one that already has it, is left as it is. Pure.
     */
    static String withPanelAction(String jailLocal) {
        if (jailLocal == null) return null;
        String[] lines = jailLocal.split("\n", -1);
        int start = -1;
        for (int i = 0; i < lines.length; i++) if (lines[i].trim().equals("[" + JAIL + "]")) { start = i; break; }
        if (start < 0) return jailLocal;
        int end = lines.length;
        for (int i = start + 1; i < lines.length; i++) if (lines[i].trim().startsWith("[")) { end = i; break; }
        int actionAt = -1, last = -1;
        for (int i = start + 1; i < end; i++) {
            String t = lines[i];
            if (t.matches("\\s*action\\s*=.*")) { actionAt = i; last = i; continue; }
            if (actionAt >= 0 && last == i - 1 && t.matches("[ \\t]+\\S.*") && !t.trim().startsWith("#")) last = i;
        }
        if (actionAt < 0) return jailLocal;
        for (int i = actionAt; i <= last; i++) if (lines[i].contains(PANEL_ACTION)) return jailLocal;
        List<String> out = new ArrayList<>(Arrays.asList(lines));
        out.add(last + 1, "           " + PANEL_ACTION);
        return String.join("\n", out);
    }

    /**
     * At panel startup: puts back what is missing, without installing anything and
     * without turning pf on.
     *
     * <p>It is needed because filter and jail are files on disk and files get lost: a package
     * update, a cleanup, a restore. If fail2ban is not there nothing happens and nothing is
     * said: installing it is a choice, and it is done from the Server page.
     */
    public static void setup() {
        try {
            AuthLog.write("PANEL_START", "0.0.0.0", "");
            if (!Files.isDirectory(Paths.get(ETC))) {
                // Saying it is the point: a panel open on a public port with nothing that
                // stops whoever tries credentials must not look fine. INFO, not WARNING: the update program stops
                // at every warning of a start, and this is a state of the machine (fail2ban is installed from the Server
                // page), not something the upgrade did.
                LOGGER.info("Nothing guards the login page: fail2ban is not installed."
                        + " Install it from the Server page, or with: pkg install -y " + ORIGIN);
                return;
            }
            boolean changed = false;
            if (!Files.isRegularFile(filter)) {
                Files.createDirectories(filter.getParent());
                AtomicReplace.textKeepingRights(filter, filterText(), "rw-r--r--");
                perms(filter, "rw-r--r--");
                changed = true;
                LOGGER.info("fail2ban: filter rewritten (" + FILTER + ")");
            }
            // The panel's action: its own file, always as this version writes it.
            if (!Files.isRegularFile(action) || !actionText().equals(read(action))) {
                Files.createDirectories(action.getParent());
                AtomicReplace.textKeepingRights(action, actionText(), "rw-r--r--");
                perms(action, "rw-r--r--");
                changed = true;
                LOGGER.info("fail2ban: the panel's action written (" + ACTION + ")");
            }
            String jail = Files.isRegularFile(jailLocal) ? read(jailLocal) : "";
            String withJail = withPanelJail(jail);
            if (jail == null) {
                LOGGER.warning("fail2ban: " + JAIL_LOCAL + " " + NOT_READ);
            } else if (withJail != null) {
                AtomicReplace.textKeepingRights(jailLocal, withJail, "rw-r--r--");
                perms(jailLocal, "rw-r--r--");
                changed = true;
                LOGGER.info("fail2ban: jail [" + JAIL + "] rewritten (" + JAIL_LOCAL + ")");
            } else {
                // A jail written before 26/11/2026: the panel's action added to the one it has.
                String withAction = withPanelAction(jail);
                if (!withAction.equals(jail)) {
                    AtomicReplace.textKeepingRights(jailLocal, withAction, "rw-r--r--");
                    perms(jailLocal, "rw-r--r--");
                    changed = true;
                    LOGGER.info("fail2ban: the panel's action added to the jail [" + JAIL + "]: behind Cloudflare the panel refuses the banned addresses itself");
                }
            }
            boolean running = Files.isExecutable(Paths.get(CLIENT)) && ok("service fail2ban status", 20);
            if (changed && running) {
                sh(CLIENT + " reload 2>&1", 60);
                // A reload adds a new action and drops it again at once (measured with fail2ban 1.1: "Flush ticket(s)
                // with daemoxcp-web-panel", and the jail kept pf alone). Restarting the jail takes both, and gives
                // back its bans to both (fail2ban's database: "Restore Ban").
                sh(CLIENT + " restart " + JAIL + " 2>&1", 60);
            }
            if (running) syncBanned();
        } catch (Exception e) {
            // It must never prevent the panel from starting.
            LOGGER.warning("fail2ban setup failed: " + e.getMessage());
        }
    }
}
