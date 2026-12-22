package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.SystemStatus.Result;
import org.json.JSONArray;
import org.json.JSONObject;
import static org.daemoxcp.web.system.SystemStatus.run;

/**
 * A new FreeBSD release: the versions there are, the checks before, whether it is published, the steps a person
 * does on the server's console, and the check after.
 *
 * <p>Split out of {@link SystemUpgrade} (CLASS-SPLIT.md, stage 4).
 */
public final class FreebsdRelease {

    private FreebsdRelease() {}

    // ---------- utilities ----------

    private static void add(JSONArray where, String id, String title, String level, String detail) {
        where.put(new JSONObject().put("id", id).put("title", title)
                .put("level", level).put("detail", detail));
    }

    private static void add(JSONArray where, String id, String title, String level,
                                 String detail, String output) {
        where.put(new JSONObject().put("id", id).put("title", title)
                .put("level", level).put("detail", detail).put("output", output));
    }

    // ---------- which versions it makes sense to go to ----------

    /**
     * The sensible target versions starting from the installed one.
     *
     * <p>Only <strong>minor</strong> upgrades within the same major series, and only to
     * versions the panel knows. A free text field would let you write 16.0 (major
     * upgrade, everything to redo), 15.9 (does not exist) or 14.4 (backwards).
     */
    public static JSONObject targetVersions() {
        JSONObject v = SystemStatus.version();
        String series = v.optString("series", "");
        JSONObject r = new JSONObject().put("currentValue", series).put("version", v);
        if (series.isEmpty()) {
            return r.put("success", false)
                    .put("error", I18n.tr("server.os.targetVersions.1"));
        }
        int p = series.indexOf('.');
        String major = series.substring(0, p);
        int min = Integer.parseInt(series.substring(p + 1));

        JSONArray choices = new JSONArray();
        for (String[] e : new String[][]{{"15.1"}, {"15.0"}, {"14.4"}}) {
            String s = e[0];
            int q = s.indexOf('.');
            if (!s.substring(0, q).equals(major)) continue;          // no major jumps
            if (Integer.parseInt(s.substring(q + 1)) <= min) continue;  // neither backwards nor standing still
            JSONObject sup = SystemStatus.supportOf(s);
            choices.put(new JSONObject().put("version", s)
                    .put("endOfSupport", sup.optString("endOfSupport"))
                    .put("daysToEnd", sup.opt("daysToEnd")));
        }
        return r.put("success", true).put("versions", choices)
                .put("note", choices.length() == 0
                    ? I18n.tr("server.os.targetVersions.2", java.util.Map.of("tableReadOn", String.valueOf(SystemStatus.TABLE_READ_ON), "series", String.valueOf(series), "supportSource", String.valueOf(SystemStatus.SUPPORT_SOURCE)))
                    : I18n.tr("server.os.targetVersions.3", java.util.Map.of("major", String.valueOf(major), "p", String.valueOf((Integer.parseInt(major) + 1)))));
    }

    // ---------- preliminary checks ----------

    /**
     * Can it start? All read-only.
     *
     * <p>The check that decides is the first one: <strong>without a way back it does not start</strong>.
     * The others say how much it costs and what to expect.
     */
    public static JSONObject preflight(String target) {
        JSONObject r = new JSONObject();
        JSONArray checks = new JSONArray();
        boolean blocking = false;

        JSONObject v = SystemStatus.version();
        r.put("version", v);
        String series = v.optString("series", "");
        r.put("currentValue", series).put("target", target == null ? "" : target);

        if (!v.optBoolean("measured")) {
            add(checks, "version", I18n.tr("server.os.preflight.1"), "block",
                    I18n.tr("server.os.pre.noVersion", java.util.Map.of("err", String.valueOf(v.optString("error")))));
            return r.put("success", true).put("checkList", checks)
                    .put("blocked", true).put("canProceed", false);
        }

        // --- 1. the way back: boot environments ---
        // "Without a way back the button does not exist". bectl(8) is FreeBSD's way of
        // having a system to go back to with a reboot; it works only on ZFS.
        Result be = run("bectl check 2>&1", 30);
        Result beList = run("bectl list 2>&1", 30);
        Result fs = run("mount -p / 2>/dev/null | awk '{print $3}'", 15);
        r.put("rootFilesystem", fs.output());
        boolean beOk = be.succeeded();
        r.put("bootEnvironments", beOk).put("bectlOutput", be.output());
        if (beOk) {
            add(checks, "bectl", I18n.tr("server.os.preflight.2"), "ok",
                    I18n.tr("server.os.preflight.3"),
                    beList.output());
        } else {
            blocking = true;
            add(checks, "bectl", I18n.tr("server.os.preflight.2"), "block",
                    I18n.tr("server.os.pre.noBectl", java.util.Map.of("root", String.valueOf(fs.output().isEmpty() ? "" : " (" + I18n.tr("server.os.pre.rootOn", java.util.Map.of("fs", String.valueOf(fs.output()))) + ")"))),
                    be.output());
        }

        // --- 2. disk space ---
        long freeMb = SystemUpgrade.number(run("df -m / | tail -1 | awk '{print $4}'", 20).output());
        r.put("freeMb", freeMb);
        if (freeMb < 0) {
            add(checks, "space", I18n.tr("server.os.pre.space"), "wait",
                    I18n.tr("server.os.preflight.4"));
        } else if (freeMb > 5000) {
            add(checks, "space", I18n.tr("server.os.pre.space"), "ok",
                    I18n.tr("server.os.preflight.5", java.util.Map.of("freeMb", String.valueOf(freeMb))));
        } else {
            blocking = true;
            add(checks, "space", I18n.tr("server.os.pre.space"), "block",
                    I18n.tr("server.os.preflight.6", java.util.Map.of("freeMb", String.valueOf(freeMb))));
        }

        // --- 3. ABI: is it a minor jump? ---
        String abi = run("pkg config ABI 2>/dev/null", 20).output().trim();
        r.put("abi", abi);
        String direction = direction(series, target);
        r.put("direction", direction);
        switch (direction) {
            case "minor" -> add(checks, "abi", I18n.tr("server.os.preflight.7"), "ok",
                    I18n.tr("server.os.pre.minor", java.util.Map.of("series", String.valueOf(series), "target", String.valueOf(target), "abi", String.valueOf(abi.isEmpty() ? "?" : abi))));
            case "major" -> {
                blocking = true;
                add(checks, "abi", I18n.tr("server.os.preflight.7"), "block",
                        I18n.tr("server.os.preflight.8", java.util.Map.of("series", String.valueOf(series), "target", String.valueOf(target), "abi", String.valueOf(abi))));
            }
            case "backward" -> {
                blocking = true;
                add(checks, "abi", I18n.tr("server.os.pre.direction"), "block",
                        I18n.tr("server.os.preflight.9", java.util.Map.of("target", String.valueOf(target), "series", String.valueOf(series))));
            }
            case "same" -> {
                blocking = true;
                add(checks, "abi", I18n.tr("server.os.pre.direction"), "block",
                        I18n.tr("server.os.preflight.10", java.util.Map.of("series", String.valueOf(series))));
            }
            default -> {
                blocking = true;
                add(checks, "abi", I18n.tr("server.os.pre.direction"), "block",
                        I18n.tr("server.os.preflight.11", java.util.Map.of("series", String.valueOf(series), "target", String.valueOf(target))));
            }
        }

        // --- 3-bis. binary updates exist only for RELEASEs ---
        // freebsd-update(8): "binary updates are available for ALPHA, BETA, RC and RELEASE";
        // "They are not available for branches such as PRERELEASE, STABLE, and CURRENT".
        String userland = v.optString("userland", "");
        boolean branchWithoutBinaries = userland.contains("-STABLE") || userland.contains("-CURRENT")
                || userland.contains("-PRERELEASE");
        if (branchWithoutBinaries) {
            blocking = true;
            add(checks, "branch", I18n.tr("server.os.preflight.12"), "block",
                    I18n.tr("server.os.preflight.13", java.util.Map.of("userland", String.valueOf(userland))));
        } else {
            add(checks, "branch", I18n.tr("server.os.preflight.12"), "ok",
                    I18n.tr("server.os.preflight.14", java.util.Map.of("userland", String.valueOf(userland))));
        }

        // --- 4. current patch level ---
        // The level is derived by SystemStatus.patchLevel(), not by this method: computing it
        // again here gave "-p13" with one hyphen too many, that is two places answering the
        // same question and one of them wrong.
        JSONObject lp = SystemStatus.patchLevel();
        String patch = lp.optString("level", "?");
        boolean noPatch = lp.optBoolean("noPatch", true);
        r.put("patchLevel", lp);
        add(checks, "patch", I18n.tr("server.os.preflight.15"), noPatch ? "wait" : "ok",
                noPatch
                ? I18n.tr("server.os.preflight.16", java.util.Map.of("patch", String.valueOf(patch)))
                : I18n.tr("server.os.preflight.17", java.util.Map.of("patch", String.valueOf(patch))));

        // --- 5. is the target release published for this architecture? ---
        // It is not a guard against the architecture: it is the only live measurement that
        // can contradict the hand-written table, if a release were not published yet.
        r.put("publication", publication(target));
        JSONObject pub = r.getJSONObject("publication");
        // It NEVER blocks, in any case: it is an extra confirmation when it succeeds, and when
        // it does not succeed it cannot say why. A check that does not tell "absent" from "I did
        // not ask" has no standing to stop anything.
        if (pub.optBoolean("checked") && pub.optBoolean("present")) {
            add(checks, "published", I18n.tr("server.os.preflight.18"), "ok",
                    I18n.tr("server.os.pre.published", java.util.Map.of("target", String.valueOf(target), "arch", String.valueOf(pub.optString("arch")), "mirror", String.valueOf(pub.optString("mirror")))));
        } else {
            add(checks, "published", I18n.tr("server.os.preflight.18"), "wait",
                    I18n.tr("server.os.pre.notChecked", java.util.Map.of("err", String.valueOf(pub.optString("error")))));
        }

        // --- 6. the panel after the reboots ---
        JSONObject panel = RcService.status();
        r.put("panel", panel);
        boolean threeStates = panel.optBoolean("exists") && panel.optBoolean("on") && panel.optBoolean("tried");
        add(checks, "panel", I18n.tr("server.os.preflight.19"), threeStates ? "ok" : "wait",
                threeStates
                ? I18n.tr("server.os.preflight.20")
                : panel.optString("summary") + " " + I18n.tr("server.os.pre.rcNotProven"));

        // --- 7. inventory of the services BEFORE ---
        JSONArray services = new JSONArray();
        for (String[] s : SystemUpgrade.SERVICES) {
            boolean exists = run("test -f /usr/local/etc/rc.d/" + s[0] + " -o -f /etc/rc.d/" + s[0], 10).succeeded();
            if (!exists) continue;
            boolean active = run("service " + s[0] + " status >/dev/null 2>&1", 20).succeeded();
            services.put(new JSONObject().put("name", s[0]).put("description", I18n.tr(s[1])).put("active", active));
        }
        r.put("services", services);
        add(checks, "services", I18n.tr("server.os.preflight.21"), "ok",
                I18n.tr("server.os.preflight.22", java.util.Map.of("length", String.valueOf(services.length()))));

        return r.put("success", true).put("checkList", checks)
                .put("blocked", blocking).put("canProceed", !blocking);
    }

    /** {@code "minor"}, {@code "major"}, {@code "backward"}, {@code "same"} or {@code "unreadable"}. */
    static String direction(String current, String target) {
        java.util.regex.Matcher a = java.util.regex.Pattern.compile("^([0-9]+)\\.([0-9]+)")
                .matcher(current == null ? "" : current);
        java.util.regex.Matcher b = java.util.regex.Pattern.compile("^([0-9]+)\\.([0-9]+)")
                .matcher(target == null ? "" : target);
        if (!a.find() || !b.find()) return "unreadable";
        int a1 = Integer.parseInt(a.group(1)), a2 = Integer.parseInt(a.group(2));
        int b1 = Integer.parseInt(b.group(1)), b2 = Integer.parseInt(b.group(2));
        if (b1 < a1 || (b1 == a1 && b2 < a2)) return "backward";
        if (b1 == a1 && b2 == a2) return "same";
        return b1 == a1 ? "minor" : "major";
    }

    /**
     * The target of the SRV record freebsd-update uses (_http._tcp.server), as host prints it, without the final dot; ""
     * when there is none. Tests answer in DNS's place.
     */
    static volatile java.util.function.Function<String, String> srvTarget = server ->
            run("host -t SRV _http._tcp." + server + " 2>/dev/null | awk '{print $NF}' | sed 's/\\.$//' | head -1", 25).output().trim();

    /**
     * Is the target release really published on the update servers, for the architecture
     * of this machine?
     *
     * <p>The server name is read from {@code /etc/freebsd-update.conf} (not invented), the real
     * mirrors are derived from the SRV record freebsd-update uses, and the manifest is requested.
     * If something does not answer the check says "I could not", never "it is not there".
     */
    public static JSONObject publication(String target) {
        JSONObject r = new JSONObject();
        if (target == null || !target.matches("[0-9]{1,2}\\.[0-9]{1,2}"))
            return r.put("checked", false).put("error", I18n.tr("server.os.publication.1"));

        String arch = run("uname -m", 10).output().trim();
        r.put("arch", arch);
        // It goes into the URL below: only what uname -m prints on FreeBSD (amd64, arm64, powerpc64le...).
        if (!arch.matches("[a-z0-9_]{1,20}"))
            return r.put("checked", false).put("error", I18n.tr("server.os.publication.2"));

        Result srv = run("grep -E '^[[:space:]]*ServerName' /etc/freebsd-update.conf 2>/dev/null "
                + "| tail -1 | awk '{print $2}'", 15);
        String server = srv.output().trim();
        // A name from a file edited by hand, put into "host -t SRV ..." through sh -c: only a host name (SafeNames).
        if (server.isEmpty() || !org.daemoxcp.web.security.SafeNames.hostName(server)) server = "update.FreeBSD.org";
        r.put("server", server);

        String m = srvTarget.apply(server);
        if (m.isEmpty())
            return r.put("checked", false)
                    .put("error", I18n.tr("server.os.publication.3", java.util.Map.of("server", String.valueOf(server))));
        // The SRV record's target comes from DNS, which whoever answers this server's queries can forge, and a DNS label
        // may hold any byte (a quote, an &, a backtick): only a host name goes on (security review 01/12/2026, F29: it
        // went into a root sh -c between single quotes, so a forged answer ran commands as root).
        if (!org.daemoxcp.web.security.SafeNames.hostName(m))
            return r.put("checked", false)
                    .put("error", I18n.tr("server.os.publication.badMirror", java.util.Map.of("server", String.valueOf(server))));
        r.put("mirror", m);

        if (!run("command -v fetch >/dev/null 2>&1", 10).succeeded())
            return r.put("checked", false)
                    .put("error", I18n.tr("server.os.publication.4"));

        String url = "http://" + m + "/" + target + "-RELEASE/" + arch + "/latest.ssl";
        r.put("url", url);
        // fetch with arguments of its own, no shell: nothing from DNS is ever read by one.
        org.daemoxcp.web.util.Shell.Result http = org.daemoxcp.web.util.Shell.run(java.time.Duration.ofSeconds(40),
                "/usr/bin/fetch", "-q", "-o", "/dev/null", "-T", "15", url);
        if (http.success())
            return r.put("checked", true).put("present", true);

        // Here lies the limit of this check, and it must be stated instead of hidden: fetch
        // exits non-zero both when the file DOES NOT EXIST and when the network does not
        // answer, and it does not tell the two apart. So a failure CANNOT become "the release
        // does not exist", and even less can it block anything: it would be a check that
        // measures one thing and asserts another.
        return r.put("checked", false)
                .put("error", I18n.tr("server.os.publication.5", java.util.Map.of("url", String.valueOf(url), "p", String.valueOf(http.outputTrim()), "arch", String.valueOf(arch))));
    }


    // ================= INSTRUCTIONS FOR THE PART A PERSON DOES =================

    /** The boot environment the preparation created, or an empty string. */
    private static String wayBackEnvironment() {
        // "prima-di-": made by the panel before 24/11/2026 (r26)
        return LegacyNames.newestBootEnvironment(run("bectl list -H 2>/dev/null", 30).output(), "before-jump-", "prima-di-");
    }

    /**
     * Any boot environment created by the panel, when the one from the preparation is not
     * there.
     *
     * <p>It is there so as not to say "you have no way back" when there is a coarser one:
     * `{@code before-patches-...}` takes you back to <em>before the patches</em>, so going
     * back to it also undoes those. It is a difference whoever presses must know, not a nuance.
     */
    private static String fallbackEnvironment() {
        // "prima-": both kinds, as the panel named them before 24/11/2026 (r26)
        return LegacyNames.newestBootEnvironment(run("bectl list -H 2>/dev/null", 30).output(),
                "before-jump-", "before-patches-", "prima-");
    }

    /** How to start the panel again by hand, with the real values of this process. */
    private static String panelStartCommand() {
        String jar = RcService.jarPath();
        String java = System.getProperty("java.home", "") + "/bin/java";
        return jar.isEmpty() ? I18n.tr("server.os.panelStartCommand.1")
                             : "'" + java + "' -jar '" + jar + "' --web";
    }

    /** A FreeBSD version to jump to, as the page sends it: N.N, nothing more. */
    public static boolean validTarget(String target) {
        return target != null && target.matches("[0-9]{1,2}\\.[0-9]{1,2}");
    }

    /**
     * The eight steps of the jump, written with the real values of this server.
     *
     * <p>It is not a postponement: it is admitting that that part needs <em>decisions</em>.
     * {@code freebsd-update upgrade} asks for confirmation and can open an editor to merge
     * the files of {@code /etc} — in here are {@code rc.conf}, the nginx configuration and
     * the MySQL one — and a merge decided by an automatic process is the way to break
     * something without anybody noticing.
     *
     * <p>The sequence is the Handbook's, chapter "Updating and Upgrading FreeBSD". The text of
     * the steps <strong>changes</strong> depending on whether the panel comes back up by itself
     * after the reboots: if it always said the same, it would contradict the card beside it.
     */
    public static JSONObject instructions(String target) {
        try {
            if (!validTarget(target))
                return new JSONObject().put("success", false).put("error", I18n.tr("server.os.publication.1"));

            JSONObject pf = preflight(target);
            boolean minor = "minor".equals(pf.optString("direction"));
            String abi = pf.optString("abi");
            String be = wayBackEnvironment();
            String fallback = be.isEmpty() ? fallbackEnvironment() : "";
            String dir = System.getProperty("user.dir", "");
            String startCommand = panelStartCommand();

            JSONObject panel = pf.optJSONObject("panel");
            boolean rcC = panel != null && panel.optBoolean("exists");
            boolean rcA = panel != null && panel.optBoolean("on");
            boolean rcP = panel != null && panel.optBoolean("tried");
            boolean comesBackAlone = rcC && rcA;
            String restartCommand = "cd '" + dir + "' && " + startCommand;

            JSONArray steps = new JSONArray();
            // Step 1 is long and interactive: if the SSH session drops, the process dies and
            // leaves an incomplete upgrade (that is why freebsd-update has -F, "proceed in
            // the case of an unfinished upgrade"). A terminal multiplexer avoids the
            // problem — but it is NOT in the FreeBSD base system, it is a package: so we
            // check whether it is there instead of suggesting a command that may not exist.
            String mux = run("command -v tmux 2>/dev/null", 10).output().trim();
            if (mux.isEmpty()) mux = run("command -v screen 2>/dev/null", 10).output().trim();
            String muxName = mux.isEmpty() ? "" : mux.substring(mux.lastIndexOf('/') + 1);
            String muxAdvice = muxName.isEmpty()
                ? I18n.tr("server.os.instructions.1", java.util.Map.of("target", String.valueOf(target)))
                : I18n.tr("server.os.instructions.2", java.util.Map.of("muxName", String.valueOf(muxName), "muxName2", String.valueOf(muxName), "muxName3", String.valueOf(muxName)));
            steps.put(new JSONObject().put("n", 1)
                .put("title", I18n.tr("server.os.instructions.3"))
                .put("cmd", (muxName.isEmpty() ? "" : muxName + " new -s jump\n")
                    + "freebsd-update -r " + target + "-RELEASE upgrade")
                .put("note", I18n.tr("server.os.instructions.4", java.util.Map.of("muxAdvice", String.valueOf(muxAdvice)))));
            steps.put(new JSONObject().put("n", 2)
                .put("title", I18n.tr("server.os.instructions.5"))
                .put("cmd", "freebsd-update install")
                .put("note", I18n.tr("server.os.instructions.6")));
            steps.put(new JSONObject().put("n", 3)
                .put("title", I18n.tr("server.os.ins.reboot"))
                .put("cmd", "shutdown -r now")
                .put("note", comesBackAlone
                    ? (rcP ? I18n.tr("server.os.ins.backProven")
                           : I18n.tr("server.os.ins.backUnproven", java.util.Map.of("cmd", String.valueOf(restartCommand))))
                    : I18n.tr("server.os.instructions.7", java.util.Map.of("restartCommand", String.valueOf(restartCommand)))));
            steps.put(new JSONObject().put("n", 4)
                .put("title", I18n.tr("server.os.instructions.8"))
                .put("cmd", "freebsd-update install")
                .put("note", I18n.tr("server.os.instructions.9")));
            if (minor) {
                steps.put(new JSONObject().put("n", 5)
                    .put("title", I18n.tr("server.os.instructions.10"))
                    .put("cmd", I18n.tr("server.os.instructions.11"))
                    .put("note", I18n.tr("server.os.ins.abiStays", java.util.Map.of("abi", String.valueOf(abi.isEmpty() ? I18n.tr("server.os.instructions.12") : abi)))));
            } else {
                steps.put(new JSONObject().put("n", 5)
                    .put("title", I18n.tr("server.os.ins.reinstallAll"))
                    .put("cmd", "pkg-static upgrade -f")
                    .put("note", I18n.tr("server.os.instructions.13")));
            }
            steps.put(new JSONObject().put("n", 6)
                .put("title", I18n.tr("server.os.ins.lastCall"))
                .put("cmd", "freebsd-update install")
                .put("note", I18n.tr("server.os.instructions.14")));
            steps.put(new JSONObject().put("n", 7)
                .put("title", I18n.tr("server.os.instructions.15"))
                .put("cmd", "shutdown -r now")
                .put("note", I18n.tr("server.os.instructions.16", java.util.Map.of("target", String.valueOf(target)))));
            steps.put(new JSONObject().put("n", 8)
                .put("title", comesBackAlone ? I18n.tr("server.os.ins.check") : I18n.tr("server.os.instructions.17"))
                .put("cmd", comesBackAlone ? I18n.tr("server.os.instructions.18") : restartCommand)
                .put("note", comesBackAlone
                    ? I18n.tr("server.os.instructions.19", java.util.Map.of("restartCommand", String.valueOf(restartCommand)))
                    : I18n.tr("server.os.instructions.20")));

            return new JSONObject().put("success", true)
                    .put("steps", steps)
                    .put("target", target)
                    .put("direction", pf.optString("direction"))
                    .put("rcBackOnly", comesBackAlone).put("rcTried", rcP)
                    .put("workDir", dir)
                    .put("back", !be.isEmpty()
                        ? I18n.tr("server.os.instructions.21", java.util.Map.of("be", String.valueOf(be)))
                        : fallback.isEmpty()
                        ? I18n.tr("server.os.instructions.22")
                        : I18n.tr("server.os.instructions.23", java.util.Map.of("fallback", String.valueOf(fallback))))
                    .put("environment", be)
                    .put("ready", !be.isEmpty() && pf.optBoolean("canProceed"))
                    .put("source", I18n.tr("server.os.instructions.24"));
        } catch (Exception e) {
            return new JSONObject().put("success", false).put("error", String.valueOf(e.getMessage()));
        }
    }

    // ================= CHECK AFTERWARDS =================

    /**
     * What has become of a service that <em>was running before</em>.
     *
     * <p>"Stopped" and "gone" are two different faults and must be kept apart: the first
     * is started again with {@code service X start}, the second means the rc.d script itself
     * is missing, and then the service is no longer there — they are two different phone calls.
     *
     * <p>It is a function of its own because that way it can be tested: the way it is
     * found out depends on absolute FreeBSD paths, but what is concluded from it does not.
     *
     * @return {@code "ok"}, {@code "stopped"} or {@code "gone"}
     */
    static String classifyService(boolean scriptPresent, boolean active) {
        if (!scriptPresent) return "gone";
        return active ? "ok" : "stopped";
    }

    /**
     * Compares the current state with the inventory taken BEFORE by the preparation.
     *
     * <p>"The system came up" is not a check: a service may not have started again and
     * nobody notices until a site stops answering. A comparison needs
     * <strong>two</strong> terms, and the first must be taken when things were working — that is
     * why the preparation writes {@code services-before.txt}, {@code packages.txt} and
     * {@code version.txt} (in Italian until 24/11/2026: they are read under both names).
     *
     * <p>Without an inventory we do not fake a check: we say there is nothing to compare with.
     */
    public static JSONObject verifyAfter() {
        JSONObject r = new JSONObject();
        JSONArray checks = new JSONArray();
        try {
            String dir = run("ls -1dt " + SystemUpgrade.BACKUP_FOLDER + "/*/ 2>/dev/null | head -1", 30).output().trim();
            if (dir.isEmpty())
                return r.put("success", false)
                        .put("error", I18n.tr("server.os.verifyAfter.1", java.util.Map.of("backupFolder", String.valueOf(SystemUpgrade.BACKUP_FOLDER))));
            r.put("inventory", dir);

            // --- version ---
            JSONObject v = SystemStatus.version();
            java.nio.file.Path inventory = java.nio.file.Path.of(dir);
            String before = run("cat " + LegacyNames.either(inventory, "version.txt", "versione.txt") + " 2>/dev/null | tr '\\n' ' '", 30).output().trim();
            r.put("versionBefore", before).put("version", v);
            add(checks, "version", I18n.tr("server.os.verifyAfter.version"), "ok",
                    I18n.tr("server.os.verifyAfter.versions", java.util.Map.of("before", String.valueOf(before.isEmpty() ? I18n.tr("server.os.verifyAfter.notNoted") : before), "k", String.valueOf(v.optString("kernelInstalled")), "u", String.valueOf(v.optString("userland")))));

            if (v.optBoolean("restartNeeded")) {
                add(checks, "reboot", I18n.tr("server.os.verifyAfter.reboot"), "wait", v.optString("restartNote"));
            } else {
                add(checks, "reboot", I18n.tr("server.os.verifyAfter.reboot"), "ok",
                        I18n.tr("server.os.verifyAfter.2"));
            }

            // --- services: those that were RUNNING before must be running now ---
            java.util.List<String> stopped = new java.util.ArrayList<>();
            java.util.List<String> gone = new java.util.ArrayList<>();
            int checked = 0;
            for (String line : run("cat " + LegacyNames.either(inventory, "services-before.txt", "servizi-prima.txt") + " 2>/dev/null", 30).output().split("\n")) {
                String[] c = line.trim().split("\\s+");
                // "attivo": an inventory written before 24/11/2026 (r26), by a jump prepared with the earlier version
                if (c.length != 2 || !("active".equals(c[1]) || "attivo".equals(c[1]))) continue;
                // The name, read back from the inventory, goes into test and service through sh -c: a service's name
                // only (SafeNames, stage 3 of the privilege separation).
                if (!org.daemoxcp.web.security.SafeNames.service(c[0])) continue;
                checked++;
                boolean scriptPresent = run(
                        "test -f /usr/local/etc/rc.d/" + c[0] + " -o -f /etc/rc.d/" + c[0], 10).succeeded();
                boolean active = scriptPresent
                        && run("service " + c[0] + " status >/dev/null 2>&1", 20).succeeded();
                switch (classifyService(scriptPresent, active)) {
                    case "gone" -> gone.add(c[0]);
                    case "stopped"  -> stopped.add(c[0]);
                    default -> { }
                }
            }
            r.put("servicesChecked", checked)
             .put("servicesStopped", new JSONArray(stopped))
             .put("servicesGone", new JSONArray(gone));
            if (checked == 0) {
                add(checks, "services", I18n.tr("server.os.verifyAfter.4"), "wait",
                        I18n.tr("server.os.verifyAfter.5"));
            } else {
                add(checks, "services", I18n.tr("server.os.verifyAfter.4"),
                        stopped.isEmpty() && gone.isEmpty() ? "ok" : "block",
                        stopped.isEmpty() && gone.isEmpty()
                        ? I18n.tr("server.os.verifyAfter.6", java.util.Map.of("checked", String.valueOf(checked)))
                        : I18n.tr("server.os.verifyAfter.missing", java.util.Map.of("n", String.valueOf(checked)))
                          + (stopped.isEmpty() ? "" : I18n.tr("server.os.verifyAfter.stopped", java.util.Map.of("list", String.valueOf(String.join(", ", stopped)))) + "  ")
                          + (gone.isEmpty() ? "" : I18n.tr("server.os.verifyAfter.gone", java.util.Map.of("list", String.valueOf(String.join(", ", gone))))));
            }

            // --- packages: none must have disappeared ---
            java.util.Map<String, String> current = new java.util.HashMap<>();
            for (String line : run("pkg query '%n %v' 2>/dev/null", 120).output().split("\n")) {
                String[] c = line.trim().split("\\s+");
                if (c.length == 2) current.put(c[0], c[1]);
            }
            java.util.List<String> missing = new java.util.ArrayList<>();
            java.util.List<String> different = new java.util.ArrayList<>();
            int totalBefore = 0;
            for (String line : run("cat " + LegacyNames.either(inventory, "packages.txt", "pacchetti.txt") + " 2>/dev/null", 60).output().split("\n")) {
                String[] c = line.trim().split("\\s+");
                if (c.length != 2) continue;
                totalBefore++;
                String versionNow = current.get(c[0]);
                if (versionNow == null) missing.add(c[0]);
                else if (!versionNow.equals(c[1])) different.add(c[0] + " " + c[1] + " -> " + versionNow);
            }
            r.put("packagesBefore", totalBefore).put("packagesNow", current.size())
             .put("packagesMissing", new JSONArray(missing))
             .put("packagesDifferent", new JSONArray(different));
            if (totalBefore == 0) {
                add(checks, "packages", I18n.tr("server.os.verifyAfter.packages"), "wait",
                        I18n.tr("server.os.verifyAfter.7"));
            } else {
                add(checks, "packages", I18n.tr("server.os.verifyAfter.packages"), missing.isEmpty() ? "ok" : "block",
                        missing.isEmpty()
                        ? I18n.tr("server.os.verifyAfter.pkgOk", java.util.Map.of("before", String.valueOf(totalBefore), "now", String.valueOf(current.size())))
                          + (different.isEmpty() ? "" : " " + I18n.tr("server.os.verifyAfter.pkgChanged", java.util.Map.of("list", String.valueOf(String.join(", ", different)))))
                        : I18n.tr("server.os.verifyAfter.pkgGone", java.util.Map.of("n", String.valueOf(missing.size()), "list", String.valueOf(String.join(", ", missing)))));
            }

            // --- are the ways back still there? ---
            // Not the raw text of "bectl list": a table with explanations, saying which one
            // can be thrown away and which cannot. It is the moment when you are tempted to
            // clean up, and it is exactly the moment when you need to know.
            JSONObject be = BootEnvironments.bootEnvironments();
            if (be.optBoolean("success")) {
                r.put("environments", be);
                JSONArray list = be.getJSONArray("environments");
                int free = 0;
                for (int i = 0; i < list.length(); i++)
                    if (list.getJSONObject(i).getBoolean("deletable")) free++;
                add(checks, "environments", I18n.tr("server.os.verifyAfter.8"), "ok",
                        I18n.tr("server.os.verifyAfter.9", java.util.Map.of("length", String.valueOf(list.length()), "free", String.valueOf(free))));
            } else {
                // Not finding the ways back is not a detail to hide at the bottom.
                add(checks, "environments", I18n.tr("server.os.verifyAfter.8"), "wait",
                        I18n.tr("server.os.verifyAfter.cannotList", java.util.Map.of("err", String.valueOf(be.optString("error")))));
            }

            boolean broken = false;
            for (int i = 0; i < checks.length(); i++)
                if ("block".equals(checks.getJSONObject(i).optString("level"))) broken = true;
            return r.put("success", true).put("checkList", checks).put("allGood", !broken);
        } catch (Exception e) {
            return r.put("success", false).put("error", String.valueOf(e.getMessage()));
        }
    }
}
