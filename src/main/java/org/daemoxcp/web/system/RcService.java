package org.daemoxcp.web.system;

import org.json.JSONObject;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.util.DiskCopy;
import org.daemoxcp.web.util.FileText;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;

/**
 * Automatic start of the panel: the rc.d script {@code /usr/local/etc/rc.d/daemoxcp_web} (before, webpanel).
 *
 * <p>Without this script, if the server restarts for any reason the panel stays
 * off and nobody says so: you have to log in over SSH and start it again by hand. With the script
 * installed and enabled it comes back up by itself, in web-only mode ({@code --web}): no
 * on-screen menu, no terminal required.
 *
 * <p>Everything is done from here: you see the exact text before anything is written, you install it, and you
 * uninstall it. Uninstalling does not stop the panel that is running — it only removes
 * the automatic start.
 */
public final class RcService {

    /** Name of the service: {@code service daemoxcp_web start} (formerly webpanel: ProductRename). */
    public static final String SERVICE_NAME = Product.ID;
    public static final String SCRIPT_PATH = "/usr/local/etc/rc.d/" + SERVICE_NAME;
    /** Where the panel keeps its things: log, copies of the script. */
    public static final String DATA_DIR = "/var/db/" + Product.SLUG;
    public static final String LOG = DATA_DIR + "/panel.log";
    private static final String COPY = DATA_DIR + "/" + SERVICE_NAME + ".rc.previous";

    private static final Logger LOGGER = Logger.getLogger(RcService.class.getName());

    private RcService() { }

    // ---------- the panel's umask (30/11/2026) ----------

    /**
     * The panel's own files private however it starts (the owner's choice "A", 30/11/2026). rc.subr gives the start
     * command the umask of {@code <name>_umask}, whoever runs {@code service daemoxcp_web start}: at boot rc gave the
     * panel 022, upgrade-panel.sh 077 (measured with procstat -s), and the panel behaved differently after each. The
     * programs it starts get 022 (Shell.CHILD_UMASK). Set in rc.conf, the variable wins over this default.
     */
    static final String UMASK_COMMENT = "# The panel's own files private (umask 077) however it starts; the programs it starts get 022, as rc\n"
            + "# gives every service at boot (Shell.CHILD_UMASK).\n";
    static final String UMASK_LINE = ": ${" + SERVICE_NAME + "_umask:=\"077\"}";

    /** The installed script and the copy of the one before; a test points them elsewhere. */
    static Path scriptFile = Path.of(SCRIPT_PATH);
    static Path copyFile = Path.of(COPY);

    /**
     * The script with the umask's line after the log's, as {@link #scriptText} writes it; null when there is nothing to
     * do: the variable is in it already (this line, or one written by hand), or the text is not this panel's script as
     * RcService writes it. Pure.
     */
    static String withUmask(String text) {
        if (text == null || text.contains(SERVICE_NAME + "_umask")) return null;
        String logLine = ": ${" + SERVICE_NAME + "_log:=";
        int at = text.indexOf(logLine);
        if (at < 0 || !text.contains("# PROVIDE: " + SERVICE_NAME + "\n") || !text.contains("run_rc_command")) return null;
        int eol = text.indexOf('\n', at);
        if (eol < 0) return null;
        return text.substring(0, eol + 1) + UMASK_COMMENT + UMASK_LINE + "\n" + text.substring(eol + 1);
    }

    /**
     * At every start (RootPartStart.bootRepairs), as root: the umask's line in the installed script when it lacks it
     * (installed before 30/11/2026), the script before kept as the copy install keeps. Effective from the next start: the
     * running panel keeps the umask it started with. A script that is not a file of root's, or not this panel's as it
     * writes them, is left alone.
     */
    public static void ensureUmaskAtBoot() {
        try {
            if (addUmask()) LOGGER.info("[RcService] DONE: " + scriptFile + " starts the panel with umask 077 however it is started"
                    + " (until now 077 after upgrade-panel.sh, 022 at boot), from the next start; the programs it starts get 022");
        } catch (Throwable t) {
            LOGGER.warning("[RcService] the umask's line not added to " + scriptFile + ": " + t.getMessage());
        }
    }

    /** True if the script was changed. */
    static boolean addUmask() throws java.io.IOException {
        if (!Files.isRegularFile(scriptFile, LinkOption.NOFOLLOW_LINKS)) return false;
        if (((Integer) Files.getAttribute(scriptFile, "unix:uid", LinkOption.NOFOLLOW_LINKS)) != 0) return false;
        String text = FileText.read(scriptFile);
        String now = withUmask(text);
        if (now == null) return false;
        if (Files.isDirectory(copyFile.getParent(), LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(copyFile))
            DiskCopy.copy(scriptFile, copyFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES, LinkOption.NOFOLLOW_LINKS);
        List<String> lines = new ArrayList<>(List.of(now.split("\n", -1)));
        if (!lines.isEmpty() && lines.get(lines.size() - 1).isEmpty()) lines.remove(lines.size() - 1);
        AtomicReplace.lines(scriptFile, lines, PosixFilePermissions.toString(Files.getPosixFilePermissions(scriptFile, LinkOption.NOFOLLOW_LINKS)));
        return true;
    }

    // ---------- running commands ----------

    /**
     * Runs the command and returns what it wrote (output + errors), what it wrote until then when it did not end in
     * time, empty when it could not be started. The output read beside the wait (Shell): until 18/12/2026 it was read
     * to its end first, and the limit never came. The script is fixed text, the values its positional parameters
     * ("$1", "$@": Shell.runShellWith, MAIL-PARITY.md stage 5).
     */
    static String sh(String script, int seconds, String... values) {
        org.daemoxcp.web.util.Shell.Result r = org.daemoxcp.web.util.Shell.runShellWith(java.time.Duration.ofSeconds(seconds), script, values);
        return r.exitCode() == -2 || r.exitCode() == -3 ? "" : r.output();
    }

    /** True if the script exited with 0 within its time; the values as in {@link #sh}. */
    static boolean ok(String script, int seconds, String... values) {
        return org.daemoxcp.web.util.Shell.runShellWith(java.time.Duration.ofSeconds(seconds), script, values).success();
    }

    /** The jar this process is running from, or empty string. */
    public static String jarPath() {
        try {
            java.io.File f = new java.io.File(
                    RcService.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            return f.isFile() ? f.getAbsolutePath() : "";
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * The working folder is a real dependency, and it is worth looking at it before
     * freezing it into a script that will start at every restart.
     *
     * <p>The panel opens {@code database/daemoxcp-web.db} and launches {@code ./install_scripts/*.sh}
     * with <em>relative</em> paths, so both depend on where it was started. The
     * scripts, though, are <em>written</em> next to the jar. As long as the panel starts from the
     * jar's folder the two coincide and nothing is noticed; if they do not coincide, the
     * panel reads the right database but does not find its scripts, and the actions on the services and
     * the creation of virtualhosts fail with "file not found".
     *
     * <p>The rc.d script uses the <em>current</em> working folder, not the jar's: that is
     * where the database with the administrator user is, and changing it would mean starting again from
     * an empty panel. But if the two differ it must be said, because it is not something that
     * one finds out at a good moment.
     *
     * @return the explanation, or empty string if there is nothing to report
     */
    public static String folderWarning() {
        String dir = System.getProperty("user.dir", "");
        String jar = jarPath();
        if (dir.isEmpty() || jar.isEmpty()) return "";
        String dirJar = Paths.get(jar).getParent() == null ? "" : Paths.get(jar).getParent().toString();
        if (dirJar.isEmpty() || dirJar.equals(dir)) return "";
        return I18n.tr("server.rc.folderWarning.1", java.util.Map.of("dir", String.valueOf(dir), "dirJar", String.valueOf(dirJar), "dir2", String.valueOf(dir)));
    }

    /** The folder in which the jar is, or empty string. */
    public static String jarFolder() {
        String jar = jarPath();
        if (jar.isEmpty()) return "";
        java.nio.file.Path p = Paths.get(jar).getParent();
        return p == null ? "" : p.toString();
    }

    /** sysrc writes YES/NO, but by hand you find anything: here the real forms are accepted. */
    private static boolean isOn(String value) {
        return org.daemoxcp.web.util.RcValue.on(value);
    }

    // ---------- status ----------

    /**
     * What is on the system now. It only reads: it touches nothing.
     *
     * <p>It distinguishes three things that are easy to confuse: the script <em>exists</em>,
     * it is <em>enabled</em>, and it has been <em>tried</em> at least once. "Installed" is not "works": the proof
     * that it works is that a pidfile exists, that is that someone really ran {@code service daemoxcp_web start}
     * — and it is the only difference that matters on the day of the restart.
     */
    public static JSONObject status() {
        JSONObject r = new JSONObject();
        try {
            boolean exists = ok("test -f " + SCRIPT_PATH, 10);
            String enabled = sh("sysrc -n " + SERVICE_NAME + "_enable 2>/dev/null", 20).trim();
            String pidfile = "/var/run/" + SERVICE_NAME + ".pid";
            String pid = ok("test -f \"$1\"", 10, pidfile)
                    ? sh("cat \"$1\" 2>/dev/null", 10, pidfile).trim() : "";
            boolean alive = pid.matches("[0-9]{1,7}") && ok("kill -0 \"$1\"", 10, pid);
            String rcvar = exists ? sh("service " + SERVICE_NAME + " rcvar 2>&1", 30).trim() : "";

            // Is this process really the one started by the service?
            long mine = ProcessHandle.current().pid();
            boolean isMe = alive && pid.equals(String.valueOf(mine));

            r.put("success", true)
             .put("path", SCRIPT_PATH)
             .put("name", SERVICE_NAME)
             .put("exists", exists)
             .put("enabled", enabled)
             .put("on", isOn(enabled))
             .put("pidfile", pidfile)
             .put("pid", pid)
             .put("tried", !pid.isEmpty())
             .put("running", alive)
             .put("isMe", isMe)
             .put("panelPid", mine)
             .put("loaded", rcvar.contains(SERVICE_NAME + "_enable"))
             .put("rcvar", rcvar)
             .put("log", LOG)
             .put("jar", jarPath())
             .put("version", PanelInfo.build().label())
             .put("dir", System.getProperty("user.dir", ""))
             .put("dirJar", jarFolder())
             .put("warning", folderWarning());

            String summary;
            if (!exists) {
                summary = I18n.tr("server.rc.status.1");
            } else if (!isOn(enabled)) {
                summary = I18n.tr("server.rc.status.2", java.util.Map.of("serviceName", String.valueOf(SERVICE_NAME), "enabled", String.valueOf(enabled)));
            } else if (pid.isEmpty()) {
                summary = I18n.tr("server.rc.status.3");
            } else if (isMe) {
                summary = I18n.tr("server.rc.status.4", java.util.Map.of("pid", String.valueOf(pid)));
            } else if (alive) {
                summary = I18n.tr("server.rc.status.5", java.util.Map.of("pid", String.valueOf(pid), "mine", String.valueOf(mine)));
            } else {
                summary = I18n.tr("server.rc.status.6", java.util.Map.of("pid", String.valueOf(pid)));
            }
            return r.put("summary", summary);
        } catch (Exception e) {
            return new JSONObject().put("success", false).put("error", String.valueOf(e.getMessage()));
        }
    }

    // ---------- the text of the script ----------

    /** The Java this panel runs with. */
    static String javaPath() { return System.getProperty("java.home", "") + "/bin/java"; }

    /**
     * Builds the rc.d script on the real values of this process: the folder it runs from,
     * the java that is executing it, the jar, and the JVM options.
     *
     * <p>They are not written by hand: they are read from the live process. A line copied months ago
     * stops matching reality without anyone noticing, and the moment in
     * which you notice is the restart.
     */
    public static String scriptText() {
        return scriptText(jarPath());
    }

    /** The same text with a given jar (ProductRename: the jar with the new name, while this one still runs from the old one). */
    public static String scriptText(String jar) {
        String dir = System.getProperty("user.dir", "");
        String binJava = javaPath();

        StringBuilder opts = new StringBuilder();
        for (String o : java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments()) {
            if (o.startsWith("-agentlib") || o.startsWith("-javaagent") || o.startsWith("-Xdebug")) continue;
            // The properties with the product's previous name (-Dwebpanel.*) with the current prefix (ProductRename).
            opts.append(' ').append(o.replace("-Dwebpanel.", "-Ddaemoxcp.web."));
        }

        return "#!/bin/sh\n"
             + "#\n"
             + "# PROVIDE: " + SERVICE_NAME + "\n"
             + "# REQUIRE: LOGIN\n"
             + "# KEYWORD: shutdown\n"
             + "#\n"
             + "# " + Product.WRITTEN + ". " + Product.NAME + " in web-only mode (--web): no menu on the screen,\n"
             + "# no terminal needed. For the menu: service " + SERVICE_NAME + " stop, then start the jar by hand without --web.\n"
             + "#\n"
             + "# Enable:  sysrc " + SERVICE_NAME + "_enable=YES\n"
             + "\n"
             + ". /etc/rc.subr\n"
             + "\n"
             + "# Started by rc.d the PATH is /sbin:/bin:/usr/sbin:/usr/bin, without /usr/local, where half of the tools\n"
             + "# the panel runs live (nginx, mysql, mysqldump, php-fpm, pkg, kafka): without this line they would look\n"
             + "# \"not installed\" and the diagnostics would be wrong.\n"
             + "PATH=/sbin:/bin:/usr/sbin:/usr/bin:/usr/local/sbin:/usr/local/bin\n"
             + "export PATH\n"
             + "\n"
             + "name=" + SERVICE_NAME + "\n"
             + "rcvar=" + SERVICE_NAME + "_enable\n"
             + "\n"
             + "load_rc_config $name\n"
             + "\n"
             + ": ${" + SERVICE_NAME + "_enable:=\"NO\"}\n"
             // The working folder is a real dependency, not a detail: the panel opens
             // database/daemoxcp-web.db and ./install_scripts/*.sh with relative paths.
             + ": ${" + SERVICE_NAME + "_dir:=\"" + dir + "\"}\n"
             + ": ${" + SERVICE_NAME + "_java:=\"" + binJava + "\"}\n"
             + ": ${" + SERVICE_NAME + "_jar:=\"" + jar + "\"}\n"
             + ": ${" + SERVICE_NAME + "_opts:=\"" + opts.toString().trim() + "\"}\n"
             + ": ${" + SERVICE_NAME + "_log:=\"" + LOG + "\"}\n"
             + UMASK_COMMENT
             + UMASK_LINE + "\n"
             + "\n"
             + "pidfile=\"/var/run/${name}.pid\"\n"
             + "# rc.subr compares the pid in the pidfile with procname: daemon -p writes the pid of the child, which is\n"
             + "# java after the exec. With /usr/sbin/daemon here, status would always say the panel is not running.\n"
             + "procname=\"${" + SERVICE_NAME + "_java}\"\n"
             + "\n"
             + "start_cmd=\"${name}_start\"\n"
             + "stop_postcmd=\"${name}_poststop\"\n"
             + "\n"
             + SERVICE_NAME + "_start()\n"
             + "{\n"
             + "\t# kill -0 rather than pgrep -F: POSIX, the same everywhere, and it can be tested.\n"
             + "\tif [ -f \"${pidfile}\" ] && kill -0 \"$(cat \"${pidfile}\")\" 2>/dev/null; then\n"
             + "\t\techo \"${name}: already running (pid $(cat ${pidfile}))\"\n"
             + "\t\treturn 1\n"
             + "\tfi\n"
             + "\tmkdir -p \"$(dirname \"${" + SERVICE_NAME + "_log}\")\"\n"
             // The log is created by daemon -o with the default mask, that is 644: anyone
             // with an account on the machine can read it. Everything the panel writes ends up
             // in there, and the panel administers the server. By creating it first at 640 the
             // content stays root's.
             + "\ttouch \"${" + SERVICE_NAME + "_log}\"\n"
             + "\tchmod 640 \"${" + SERVICE_NAME + "_log}\"\n"
             + "\t# The log grows by appending: past 10 MB it is set aside.\n"
             + "\tif [ -f \"${" + SERVICE_NAME + "_log}\" ] && [ $(stat -f %z \"${" + SERVICE_NAME + "_log}\") -gt 10485760 ]; then\n"
             + "\t\tmv \"${" + SERVICE_NAME + "_log}\" \"${" + SERVICE_NAME + "_log}.1\"\n"
             + "\tfi\n"
             + "\techo \"Starting ${name} (web only). Log: ${" + SERVICE_NAME + "_log}\"\n"
             + "\t/usr/sbin/daemon -f -o \"${" + SERVICE_NAME + "_log}\" -p \"${pidfile}\" -t \"${name}\" \\\n"
             + "\t\t/bin/sh -c \"cd '${" + SERVICE_NAME + "_dir}' && exec '${" + SERVICE_NAME + "_java}' ${" + SERVICE_NAME + "_opts} -jar '${" + SERVICE_NAME + "_jar}' --web\"\n"
             + "}\n"
             + "\n"
             + SERVICE_NAME + "_poststop()\n"
             + "{\n"
             + "\trm -f \"${pidfile}\"\n"
             + "}\n"
             + "\n"
             + "run_rc_command \"$1\"\n";
    }

    // ---------- install ----------

    /**
     * With {@code run=false} it only shows what would be written and where.
     * With {@code run=true} it writes it, makes it executable and enables it.
     *
     * <p>It does not start the service: the panel is already running and two instances would fight over
     * the port.
     */
    public static JSONObject install(boolean run) {
        JSONObject r = new JSONObject();
        try {
            String jar = jarPath();
            if (jar.isEmpty())
                return r.put("success", false)
                        .put("error", I18n.tr("server.rc.install.1"));

            String text = scriptText();
            r.put("path", SCRIPT_PATH).put("name", SERVICE_NAME).put("text", text)
             .put("dir", System.getProperty("user.dir", "")).put("jar", jar)
             .put("java", javaPath())
             .put("dirJar", jarFolder())
             .put("warning", folderWarning())
             .put("log", LOG);

            boolean exists = ok("test -f " + SCRIPT_PATH, 10);
            String enabled = sh("sysrc -n " + SERVICE_NAME + "_enable 2>/dev/null", 20).trim();
            r.put("exists", exists).put("enabled", enabled);
            if (!run) return r.put("success", true).put("executed", false);

            // The syntax is checked BEFORE putting the file where the system will run it
            // at boot: a broken rc.d script can stop the boot sequence.
            if (!ok("mkdir -p " + DATA_DIR, 20))
                return r.put("success", false).put("error", I18n.tr("server.rc.install.2", java.util.Map.of("dataDir", String.valueOf(DATA_DIR))));
            String probe = DATA_DIR + "/" + SERVICE_NAME + ".rc.test";
            Files.write(Paths.get(probe), org.daemoxcp.web.util.FileText.bytes(text));
            String syntax = sh("sh -n \"$1\" 2>&1", 30, probe).trim();
            if (!syntax.isEmpty()) {
                ok("rm -f \"$1\"", 15, probe);
                return r.put("success", false)
                        .put("error", I18n.tr("server.rc.install.3", java.util.Map.of("syntax", String.valueOf(syntax))));
            }

            // If there was already one, a copy of it is kept: it is the only way to go back
            // if that one had been adapted by hand.
            if (exists) ok("cp -p " + SCRIPT_PATH + " " + COPY + " && fsync " + COPY, 20);
            // Whole or not at all: until 18/12/2026 written in place, so a stop half way left half a script, and the
            // panel did not start at the next boot.
            AtomicReplace.text(Paths.get(SCRIPT_PATH), text, "rwxr-xr-x");
            ok("rm -f \"$1\"", 15, probe);
            boolean sysrc = ok("sysrc " + SERVICE_NAME + "_enable=YES", 30);

            // The test that matters: does rc.subr load it without errors?
            String rcvar = sh("service " + SERVICE_NAME + " rcvar 2>&1", 30).trim();
            boolean loaded = rcvar.contains(SERVICE_NAME + "_enable");
            String current = sh("sysrc -n " + SERVICE_NAME + "_enable 2>/dev/null", 20).trim();

            return r.put("success", true).put("executed", true)
                    .put("previousCopy", exists ? COPY : "")
                    .put("enabledNow", sysrc ? current : "?")
                    .put("loaded", loaded).put("rcvar", rcvar)
                    .put("note", I18n.tr("server.rc.install.4", java.util.Map.of("serviceName", String.valueOf(SERVICE_NAME))));
        } catch (Exception e) {
            return new JSONObject().put("success", false).put("error", String.valueOf(e.getMessage()));
        }
    }

    // ---------- removal ----------

    /**
     * Removes the automatic start: deletes the script and the variable in rc.conf.
     *
     * <p>It does not stop the panel. If you are reading this page from a panel started by the
     * service, that process keeps running exactly as before: the only change is that at the
     * next restart it will not come back up by itself. Stopping it here would mean slamming shut
     * the very page from which you pressed the button.
     *
     * <p>Before deleting, it makes a copy of the script in {@code /var/db/daemoxcp-web}.
     */
    public static JSONObject remove(boolean run) {
        JSONObject r = new JSONObject();
        try {
            boolean exists = ok("test -f " + SCRIPT_PATH, 10);
            String enabled = sh("sysrc -n " + SERVICE_NAME + "_enable 2>/dev/null", 20).trim();
            String pidfile = "/var/run/" + SERVICE_NAME + ".pid";
            String pid = ok("test -f \"$1\"", 10, pidfile)
                    ? sh("cat \"$1\" 2>/dev/null", 10, pidfile).trim() : "";
            boolean alive = pid.matches("[0-9]{1,7}") && ok("kill -0 \"$1\"", 10, pid);
            boolean isMe = alive && pid.equals(String.valueOf(ProcessHandle.current().pid()));

            r.put("path", SCRIPT_PATH).put("name", SERVICE_NAME)
             .put("exists", exists).put("enabled", enabled)
             .put("pid", pid).put("running", alive).put("isMe", isMe)
             .put("copy", COPY)
             .put("effect", isMe
                 ? I18n.tr("server.rc.remove.1", java.util.Map.of("pid", String.valueOf(pid)))
                 : alive
                 ? I18n.tr("server.rc.remove.2", java.util.Map.of("pid", String.valueOf(pid)))
                 : I18n.tr("server.rc.remove.3"));

            if (!exists && enabled.isEmpty())
                return r.put("success", true).put("executed", false).put("todoList", false)
                        .put("note", I18n.tr("server.rc.remove.4", java.util.Map.of("serviceName", String.valueOf(SERVICE_NAME))));
            r.put("todoList", true);
            if (!run) return r.put("success", true).put("executed", false);

            // Copy before deleting: if the script had been adapted by hand, it is the only
            // way to get it back.
            boolean copied = false;
            if (exists) {
                ok("mkdir -p " + DATA_DIR, 20);
                copied = ok("cp -p " + SCRIPT_PATH + " " + COPY + " && fsync " + COPY, 20);
                if (!copied)
                    return r.put("success", false)
                            .put("error", I18n.tr("server.rc.remove.5", java.util.Map.of("copy", String.valueOf(COPY))));
            }

            boolean removed = !exists || ok("rm -f " + SCRIPT_PATH, 20);
            // sysrc -x removes the variable from rc.conf instead of writing NO into it: the line disappears
            // entirely, as if it had never been put there.
            boolean disabled = enabled.isEmpty() || ok("sysrc -x " + SERVICE_NAME + "_enable", 30);

            // The test that matters: the file is no longer there and sysrc no longer knows anything about it.
            boolean fileStillThere = ok("test -f " + SCRIPT_PATH, 10);
            String varStillThere = sh("sysrc -n " + SERVICE_NAME + "_enable 2>/dev/null", 20).trim();
            boolean done = !fileStillThere && varStillThere.isEmpty();

            return r.put("success", done).put("executed", true)
                    .put("copied", copied)
                    .put("fileRemoved", removed && !fileStillThere)
                    .put("variableRemoved", disabled && varStillThere.isEmpty())
                    .put("leftoverVariable", varStillThere)
                    .put("error", done ? "" :
                        (fileStillThere ? I18n.tr("server.rc.remove.6", java.util.Map.of("scriptPath", String.valueOf(SCRIPT_PATH))) : "")
                        + (varStillThere.isEmpty() ? "" : I18n.tr("server.rc.remove.7", java.util.Map.of("serviceName", String.valueOf(SERVICE_NAME), "varStillThere", String.valueOf(varStillThere)))))
                    .put("note", done
                        ? I18n.tr("server.rc.removed", java.util.Map.of("name", String.valueOf(SERVICE_NAME)))
                          + (copied ? " " + I18n.tr("server.rc.copyKept", java.util.Map.of("copy", String.valueOf(COPY))) : "")
                        : I18n.tr("server.rc.remove.8"));
        } catch (Exception e) {
            return new JSONObject().put("success", false).put("error", String.valueOf(e.getMessage()));
        }
    }
}
