package org.daemoxcp.web.system;

import org.daemoxcp.web.util.Shell;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * A command as a user without privileges, from the root part: {@code chroot -u <user> -g <group> -G <groups> /}, with
 * an environment of the panel's choosing (28/11/2026, security review, group B).
 *
 * <p>Why the environment matters: chroot(8) starts as root and drops to the user only after it has started. Until then
 * the dynamic linker reads LD_PRELOAD, LD_LIBRARY_PATH and their kin from the environment and loads what they name
 * into that root process (rtld(1); it ignores them only for set-user-ID programs, and chroot is not one). Measured on
 * the VM: a site's user wrote {@code LD_PRELOAD=<its own library>} in its crontab, the Cron page's "Run now" gave the
 * crontab's variables to chroot, and the library ran as uid 0. So chroot always gets {@link #environment()}, which
 * nobody else writes; whatever the command itself needs goes after the drop ({@code /usr/bin/env -i NAME=VALUE ...}).
 *
 * <p>Why {@code -G}: without it the command keeps root's supplementary groups, wheel and operator, and operator reads
 * the raw disks (measured by DaemoxCP Mail on 2026-11-07; PanelSeparation says the same).
 */
public final class RunAs {

    private RunAs() {}

    /** FreeBSD's PATH with /usr/local: what a command run as another user finds. */
    public static final String PATH = "/sbin:/bin:/usr/sbin:/usr/bin:/usr/local/sbin:/usr/local/bin";

    /** A user or group as chroot takes it: a system name or a number. */
    private static final Pattern NAME = Pattern.compile("[a-z_][a-z0-9_-]{0,31}|[0-9]{1,10}");
    /** The supplementary groups: numbers or names, separated by commas. */
    private static final Pattern GROUPS = Pattern.compile("(?:[a-z_][a-z0-9_-]{0,31}|[0-9]{1,10})(?:,(?:[a-z_][a-z0-9_-]{0,31}|[0-9]{1,10})){0,63}");

    /** The environment chroot starts with: a PATH and the language of the C library, nothing else. */
    public static Map<String, String> environment() {
        Map<String, String> env = new TreeMap<>();
        env.put("PATH", PATH);
        env.put("LANG", "C.UTF-8");
        return Collections.unmodifiableMap(env);
    }

    /**
     * {@code /usr/sbin/chroot -u <user> -g <group> -G <groups> /}: the user, its group, and only the groups given.
     * IllegalArgumentException for a name that is not a system name or a number.
     */
    public static List<String> prefix(String user, String group, String groups) {
        if (user == null || !NAME.matcher(user).matches()) throw new IllegalArgumentException("not a user: " + user);
        if (group == null || !NAME.matcher(group).matches()) throw new IllegalArgumentException("not a group: " + group);
        if (groups == null || !GROUPS.matcher(groups).matches()) throw new IllegalArgumentException("not a list of groups: " + groups);
        return List.of("/usr/sbin/chroot", "-u", user, "-g", group, "-G", groups, "/");
    }

    /** The command as {@code user}, with its group {@code group} and no other. */
    public static List<String> argv(String user, String group, List<String> command) {
        List<String> argv = new ArrayList<>(prefix(user, group, group));
        argv.addAll(command);
        return argv;
    }

    /** Runs the command as {@code user}:{@code group} with {@link #environment()}. */
    public static Shell.Result run(Duration timeout, String user, String group, String... command) {
        return Shell.runWithEnvironment(timeout, environment(), argv(user, group, List.of(command)).toArray(new String[0]));
    }

    /**
     * Runs the command as {@code user}:{@code group}, with {@link #environment()} for chroot and, after the drop, exactly
     * {@code environment} for the command ({@code /usr/bin/env -i}), in {@code folder} ({@code env -C}, as the user).
     */
    public static Shell.Result runIn(Duration timeout, String user, String group, String folder, Map<String, String> environment,
                                     String... command) {
        return Shell.runWithEnvironment(timeout, environment(),
                argv(user, group, afterDrop(folder, environment, List.of(command))).toArray(new String[0]));
    }

    /**
     * {@code /usr/bin/env -i [-C folder] NAME=VALUE ... command}: what the command gets, set after the drop. A name must
     * be a variable's name, so that env(1) cannot read it as an option or as the command.
     */
    public static List<String> afterDrop(String folder, Map<String, String> environment, List<String> command) {
        List<String> argv = new ArrayList<>(List.of("/usr/bin/env", "-i"));
        if (folder != null) argv.addAll(List.of("-C", folder));
        for (Map.Entry<String, String> e : new TreeMap<>(environment).entrySet()) {
            if (!e.getKey().matches("[A-Za-z_][A-Za-z0-9_]{0,63}")) throw new IllegalArgumentException("not a variable: " + e.getKey());
            argv.add(e.getKey() + "=" + e.getValue());
        }
        // A program with "=" in its name would be one more variable to env(1), and the next argument the program.
        if (command.isEmpty() || command.get(0).contains("=") || command.get(0).startsWith("-"))
            throw new IllegalArgumentException("not a program: " + (command.isEmpty() ? "" : command.get(0)));
        argv.addAll(command);
        return argv;
    }
}
