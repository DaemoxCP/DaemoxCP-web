package org.daemoxcp.web.system;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The panel moves from its previous name (FreeBSD Web Panel, "webpanel" on disk) to DaemoxCP Web (17/11/2026), on a
 * machine installed earlier.
 *
 * <p>A real server still runs the panel of 11/10/2026 under the previous name (commit 48950dec: the jar
 * freebsd_web_panel-1.jar, the service webpanel, run as root): this migration is what moves it, rehearsed first on a test
 * machine set up with that very jar. The previous names are here, in the code of this migration, and only here. In
 * this order, at the start of the service (--web) or of the menu, as root:
 * <ol>
 *   <li>the configuration database, database/web_panel.db, becomes database/daemoxcp-web.db: this is done by
 *       {@link #configDatabase()} in every process, before anyone opens it; the web_panel_* columns become
 *       panel_* right after opening (db.Database);</li>
 *   <li>the data folder /var/db/webpanel becomes /var/db/daemoxcp-web, with the log panel.log in place of
 *       {@code pannello.log}; the startup script that mentions it is rewritten by the next step;</li>
 *   <li>the service: /usr/local/etc/rc.d/webpanel and the webpanel_* variables become daemoxcp_web, the pidfile
 *       follows, the jar also takes the name daemoxcp-web.jar with a link to the same file (moving it
 *       while the virtual machine is using it stops the loading of the drivers: seen on the mail panel on 17/11/2026);
 *       the previous name is removed by the following start;</li>
 *   <li>the fail2ban jail for logins, webpanel-auth, becomes daemoxcp-web-auth: log with its copies, filter,
 *       jail.local section, rotation; fail2ban-client -t, reload, and the new jail must be there, otherwise everything
 *       goes back to how it was. The current bans of the previous jail do not carry over: they expire within the hour.</li>
 * </ol>
 * On a machine already migrated, or installed with this version, no step finds anything.
 */
public final class ProductRename {

    private static final Logger LOGGER = Logger.getLogger(ProductRename.class.getName());

    static final String OLD_ID = "webpanel";
    static final String OLD_DATA = "/var/db/webpanel";
    static final String OLD_JAIL = "webpanel-auth";
    static final String OLD_JAR = "freebsd_web_panel";
    /** The line with which the previous versions signed the startup script. */
    static final String OLD_RC_MARK = "Generato dal pannello il giorno dell'installazione";
    static final String OLD_FILTER_MARK = "# Filtro per il pannello web FreeBSD (scritto dal pannello).";

    private ProductRename() {}

    /** True for the process that can do the migration: root, and the service (--web) or the menu (without arguments). */
    public static boolean applies(String[] args) {
        if (!"root".equals(System.getProperty("user.name"))) return false;
        if (args.length == 0) return true;
        for (String a : args) if ("--web".equals(a)) return true;
        return false;
    }

    /** The configuration database with the previous name: in every process, before opening it. */
    public static void configDatabase() {
        for (String suffix : new String[] {"-journal", "-wal", "-shm", ""}) {
            Path from = Path.of("database", "web_panel.db" + suffix), to = Path.of("database", Product.SLUG + ".db" + suffix);
            move(from, to);
        }
    }

    public static void atServiceStart() {
        step("old names in the data folder", PathMigration::run);
        step("data folder", ProductRename::dataFolder);
        step("service", ProductRename::service);
        step("jail", ProductRename::jail);
        step("jar", ProductRename::oldJarName);
    }

    private static void step(String name, Runnable r) {
        try {
            r.run();
        } catch (Throwable t) {
            LOGGER.warning("[ProductRename] " + name + " failed: " + t);
        }
    }

    private static boolean move(Path from, Path to) {
        if (!Files.exists(from, LinkOption.NOFOLLOW_LINKS)) return false;
        if (Files.exists(to, LinkOption.NOFOLLOW_LINKS)) {
            LOGGER.warning("[ProductRename] LEFT: both " + from + " and " + to + " exist: the old one left in place");
            return false;
        }
        try {
            if (to.getParent() != null) Files.createDirectories(to.getParent());
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
            LOGGER.info("[ProductRename] DONE: " + from + " -> " + to);
            return true;
        } catch (IOException e) {
            LOGGER.warning("[ProductRename] LEFT: " + from + " could not be moved to " + to + ": " + e.getMessage());
            return false;
        }
    }

    // ===================== the data folder =====================

    static void dataFolder() {
        Path oldDir = Path.of(OLD_DATA), newDir = Path.of(RcService.DATA_DIR);
        if (!move(oldDir, newDir)) return;
        // The log and the copies of the script with the current name.
        move(newDir.resolve("pannello.log"), newDir.resolve("panel.log"));
        move(newDir.resolve("pannello.log.1"), newDir.resolve("panel.log.1"));
        move(newDir.resolve(OLD_ID + ".rc.precedente"), newDir.resolve(OLD_ID + ".rc.previous"));
    }

    // ===================== the service =====================

    static void service() {
        Path oldScript = Path.of("/usr/local/etc/rc.d", OLD_ID), newScript = Path.of(RcService.SCRIPT_PATH);
        if (!Files.isRegularFile(oldScript, LinkOption.NOFOLLOW_LINKS)) return;
        if (Files.exists(newScript, LinkOption.NOFOLLOW_LINKS)) {
            LOGGER.warning("[ProductRename] LEFT: both " + oldScript + " and " + newScript + " exist");
            return;
        }
        String text;
        try {
            text = Files.readString(oldScript, StandardCharsets.UTF_8);
        } catch (IOException e) {
            LOGGER.warning("[ProductRename] LEFT: " + oldScript + " cannot be read: " + e.getMessage());
            return;
        }
        if (!text.contains(OLD_RC_MARK) && !text.contains(Product.WRITTEN)) {
            LOGGER.warning("[ProductRename] LEFT: " + oldScript + " was not written by the panel");
            return;
        }
        Map<String, String> set = new LinkedHashMap<>();
        for (String v : List.of("enable", "dir", "java", "jar", "opts", "log")) {
            String value = sh("sysrc -n \"$1\" 2>/dev/null", OLD_ID + "_" + v);
            if (value != null && !value.isBlank()) set.put(v, value.trim());
        }
        String oldJar = RcService.jarPath(), newJar = renamedJar(oldJar);
        boolean linked = false, written = false, pidMoved = false;
        List<String> varsWritten = new ArrayList<>();
        Path temp = newScript.resolveSibling("." + newScript.getFileName() + ".panel-new");
        Path oldPid = Path.of("/var/run/" + OLD_ID + ".pid"), newPid = Path.of("/var/run/" + RcService.SERVICE_NAME + ".pid");
        Path copy = Path.of(RcService.DATA_DIR, OLD_ID + ".rc.removed");
        try {
            if (!newJar.equals(oldJar) && Files.isRegularFile(Path.of(oldJar)) && !Files.exists(Path.of(newJar))) {
                Files.createLink(Path.of(newJar), Path.of(oldJar));
                linked = true;
            }
            Files.writeString(temp, RcService.scriptText(newJar.isEmpty() ? oldJar : newJar), StandardCharsets.UTF_8);
            if (!ok("sh -n \"$1\"", temp.toString())) throw new IllegalStateException("sh -n refuses the new script");
            Files.setPosixFilePermissions(temp, PosixFilePermissions.fromString("rwxr-xr-x"));
            Files.move(temp, newScript, StandardCopyOption.ATOMIC_MOVE);
            written = true;
            for (Map.Entry<String, String> e : set.entrySet()) {
                String value = switch (e.getKey()) {
                    case "jar" -> newJar;
                    case "opts" -> e.getValue().replace("-D" + OLD_ID + ".", "-Ddaemoxcp.web.");
                    default -> e.getValue().replace(OLD_DATA + "/pannello.log", RcService.LOG).replace(OLD_DATA, RcService.DATA_DIR);
                };
                // One word NAME=value, as the quoted one of before gave sysrc (its quotes still taken out of the
                // value).
                if (!ok("sysrc \"$1\"", RcService.SERVICE_NAME + "_" + e.getKey() + "=" + value.replace("'", "")))
                    throw new IllegalStateException("sysrc " + RcService.SERVICE_NAME + "_" + e.getKey() + " failed");
                varsWritten.add(e.getKey());
            }
            if (Files.isRegularFile(oldPid) && !Files.exists(newPid)) {
                Files.move(oldPid, newPid, StandardCopyOption.ATOMIC_MOVE);
                pidMoved = true;
            }
            Files.createDirectories(copy.getParent());
            Files.move(oldScript, copy, StandardCopyOption.REPLACE_EXISTING);
            for (String v : set.keySet()) ok("sysrc -x \"$1\"", OLD_ID + "_" + v);
            String rcvar = sh("service \"$1\" rcvar 2>&1", RcService.SERVICE_NAME);
            String enabled = set.getOrDefault("enable", "NO");
            if (rcvar == null || !rcvar.contains(RcService.SERVICE_NAME + "_enable=\"" + enabled + "\""))
                throw new IllegalStateException("service " + RcService.SERVICE_NAME + " rcvar says " + rcvar);
        } catch (IOException | RuntimeException e) {
            try {
                Files.deleteIfExists(temp);
                if (Files.exists(copy) && !Files.exists(oldScript)) Files.move(copy, oldScript);
                for (String v : set.keySet()) ok("sysrc \"$1\"", OLD_ID + "_" + v + "=" + set.get(v).replace("'", ""));
                for (String v : varsWritten) ok("sysrc -x \"$1\"", RcService.SERVICE_NAME + "_" + v);
                if (pidMoved) Files.move(newPid, oldPid);
                if (written) Files.deleteIfExists(newScript);
                if (linked) Files.deleteIfExists(Path.of(newJar));
            } catch (IOException x) {
                LOGGER.warning("[ProductRename] the service could not be put back completely: " + x.getMessage());
            }
            LOGGER.warning("[ProductRename] ROLLED_BACK: the service keeps the name " + OLD_ID + ": " + e.getMessage());
            return;
        }
        LOGGER.info("[ProductRename] DONE: " + oldScript + " -> " + newScript + " (copy in " + copy + "), rc.conf "
                + set.keySet() + " now " + RcService.SERVICE_NAME + "_*" + (pidMoved ? ", pidfile " + newPid : "")
                + (linked ? ", jar also " + newJar + " (the same file: the old name goes at the next start)" : ""));
    }

    /** The jar with the new name in the same folder, if its name is the previous one. */
    static String renamedJar(String jar) {
        if (jar == null || jar.isEmpty()) return jar == null ? "" : jar;
        Path p = Path.of(jar);
        String f = p.getFileName().toString();
        if (!f.startsWith(OLD_JAR) || !f.endsWith(".jar")) return jar;
        return (p.getParent() == null ? Path.of(Product.SLUG + ".jar") : p.getParent().resolve(Product.SLUG + ".jar")).toString();
    }

    /** The panel runs from the jar with the current name: the previous name beside it, if it is the same file, goes away. */
    static void oldJarName() {
        try {
            Path running = Path.of(RcService.jarPath());
            if (!Files.isRegularFile(running) || !running.getFileName().toString().startsWith(Product.SLUG)) return;
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(running.getParent(), OLD_JAR + "*.jar")) {
                for (Path o : ds) {
                    if (Files.isRegularFile(o, LinkOption.NOFOLLOW_LINKS) && Files.isSameFile(o, running)) {
                        Files.delete(o);
                        LOGGER.info("[ProductRename] the jar's name of before (" + o + ") removed: the panel runs from " + running);
                    }
                }
            }
        } catch (Exception e) {
            LOGGER.info("[ProductRename] the jar's name of before is still there: " + e.getMessage());
        }
    }

    // ===================== the jail =====================

    static void jail() {
        Path f2b = Path.of(Fail2ban.ETC), logs = Path.of("/var/log");
        Path oldFilter = f2b.resolve("filter.d/" + OLD_JAIL + ".conf"), newFilter = Path.of(Fail2ban.FILTER);
        Path jailLocal = Path.of(Fail2ban.JAIL_LOCAL);
        Path oldRot = Path.of("/usr/local/etc/newsyslog.conf.d/" + OLD_JAIL + ".conf");
        Path newRot = Path.of("/usr/local/etc/newsyslog.conf.d/" + Fail2ban.JAIL + ".conf");
        String oldLog = logs.resolve(OLD_JAIL + ".log").toString(), newLog = AuthLog.FILE;
        String jail;
        try {
            jail = Files.isRegularFile(jailLocal) ? Files.readString(jailLocal, StandardCharsets.UTF_8) : "";
        } catch (IOException e) {
            LOGGER.warning("[ProductRename] LEFT: " + jailLocal + " cannot be read: " + e.getMessage());
            return;
        }
        Matcher h = Pattern.compile("(?m)^\\[" + Pattern.quote(OLD_JAIL) + "\\]\\s*$").matcher(jail);
        boolean section = h.find();
        if (!section && !Files.exists(oldFilter) && !Files.exists(Path.of(oldLog)) && !Files.exists(oldRot)) return;
        if (jail.contains("[" + Fail2ban.JAIL + "]") || Files.exists(newFilter)) {
            LOGGER.warning("[ProductRename] LEFT: both " + OLD_JAIL + " and " + Fail2ban.JAIL + " exist in fail2ban");
            return;
        }
        List<Path[]> moved = new ArrayList<>();
        String rotBefore = null;
        try {
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(logs, OLD_JAIL + ".log*")) {
                for (Path f : ds) {
                    Path to = logs.resolve(Fail2ban.JAIL + f.getFileName().toString().substring(OLD_JAIL.length()));
                    if (Files.exists(to)) continue;
                    Files.move(f, to, StandardCopyOption.ATOMIC_MOVE);
                    moved.add(new Path[] {f, to});
                }
            }
            if (Files.exists(oldFilter)) {
                String f = Files.readString(oldFilter, StandardCharsets.UTF_8);
                Files.move(oldFilter, newFilter, StandardCopyOption.ATOMIC_MOVE);
                moved.add(new Path[] {oldFilter, newFilter});
                // The filter written by the panel takes the current text; one changed by hand stays as it is.
                if (f.startsWith(OLD_FILTER_MARK)) Files.writeString(newFilter, Fail2ban.filterText(), StandardCharsets.UTF_8);
            }
            if (section) {
                int start = h.start();
                Matcher next = Pattern.compile("(?m)^\\[").matcher(jail);
                int end = next.find(h.end()) ? next.start() : jail.length();
                String s = jail.substring(start, end).replace("[" + OLD_JAIL + "]", "[" + Fail2ban.JAIL + "]")
                        .replace(oldLog, newLog).replace("name=" + OLD_JAIL, "name=" + Fail2ban.JAIL);
                s = Pattern.compile("(?m)^(filter\\s*=\\s*)" + Pattern.quote(OLD_JAIL) + "\\s*$").matcher(s)
                        .replaceAll("$1" + Matcher.quoteReplacement(Fail2ban.JAIL));
                Files.writeString(jailLocal, jail.substring(0, start) + s + jail.substring(end), StandardCharsets.UTF_8);
            }
            if (Files.exists(oldRot)) {
                rotBefore = Files.readString(oldRot, StandardCharsets.UTF_8);
                Files.move(oldRot, newRot, StandardCopyOption.ATOMIC_MOVE);
                moved.add(new Path[] {oldRot, newRot});
                Files.writeString(newRot, rotBefore.replace(oldLog, newLog), StandardCharsets.UTF_8);
            }
            if (ok(Fail2ban.CLIENT + " ping")) {
                if (!ok(Fail2ban.CLIENT + " -t")) throw new IllegalStateException("fail2ban-client -t refuses the renamed jail");
                if (!ok(Fail2ban.CLIENT + " reload")) throw new IllegalStateException("fail2ban-client reload failed");
                if (section && !ok(Fail2ban.CLIENT + " status " + Fail2ban.JAIL))
                    throw new IllegalStateException("fail2ban has no jail " + Fail2ban.JAIL + " after the reload");
            }
        } catch (IOException | RuntimeException e) {
            try {
                if (section) Files.writeString(jailLocal, jail, StandardCharsets.UTF_8);
                if (rotBefore != null && Files.exists(newRot)) Files.writeString(newRot, rotBefore, StandardCharsets.UTF_8);
                for (int i = moved.size() - 1; i >= 0; i--) Files.move(moved.get(i)[1], moved.get(i)[0], StandardCopyOption.REPLACE_EXISTING);
                ok(Fail2ban.CLIENT + " reload");
            } catch (IOException x) {
                LOGGER.warning("[ProductRename] the jail could not be put back completely: " + x.getMessage());
            }
            LOGGER.warning("[ProductRename] ROLLED_BACK: the jail keeps the name " + OLD_JAIL + ": " + e.getMessage());
            return;
        }
        LOGGER.info("[ProductRename] DONE: the jail " + OLD_JAIL + " is now " + Fail2ban.JAIL + " (log " + newLog
                + ", filter, jail.local, newsyslog); the bans of before expire within the hour");
    }

    // ===================== commands =====================

    /** How long each command of the rename may run; the tests shorten it. */
    static volatile java.time.Duration commandLimit = java.time.Duration.ofMinutes(2);

    /**
     * What the command wrote, or null when it failed or did not end within {@link #commandLimit}. The output read
     * beside the wait (Shell): until 18/12/2026 it was read to its end first, and the limit never came.
     */
    static String sh(String script, String... values) {
        // The script is fixed text, the values its positional parameters (Shell.runShellWith, MAIL-PARITY.md stage 5).
        org.daemoxcp.web.util.Shell.Result r = org.daemoxcp.web.util.Shell.runShellWith(commandLimit, script, values);
        return r.success() ? r.output() : null;
    }

    /** Whether the script ended with 0 in time; what it wrote is not kept (until 18/12/2026, sent to /dev/null). */
    private static boolean ok(String script, String... values) {
        return sh(script, values) != null;
    }
}
