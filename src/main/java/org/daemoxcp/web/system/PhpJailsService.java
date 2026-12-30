package org.daemoxcp.web.system;

import org.daemoxcp.web.util.Shell;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.logging.Logger;

/**
 * The PHP jails started with the server by a service of their own, as the FTP one is, so that jail_enable and jail_list
 * stay as whoever manages the server wrote them. Until 28/12/2026 each PHP jail was added to jail_list: for rc an empty
 * list means every jail of /etc/jail.conf and a list means only those in it, so on a server with jails of its own and no
 * list, those did not start any more at the next boot; and with the last PHP jail removed, an emptied list started them all.
 */
final class PhpJailsService {

    private static final Logger LOGGER = Logger.getLogger(PhpJailsService.class.getName());

    static final String NAME = "daemoxcp_php_jails";
    static Path script = Path.of("/usr/local/etc/rc.d/" + NAME);
    /** The server's own jails, whoever made them. */
    static Path jailConf = Path.of("/etc/jail.conf");
    private static final Duration LIMIT = Duration.ofSeconds(30);
    /** Whether the update program is at work, and how often it is asked. The tests change them. */
    static BooleanSupplier underWay = PanelUpdate::underWay;
    static Duration every = Duration.ofSeconds(5);

    private PhpJailsService() {}

    /** The rc.d script. Each jail goes through FreeBSD's own "jail" service, asked for by name. Pure. */
    static String text(String confDir) {
        return """
                #!/bin/sh
                #
                # PROVIDE: @NAME@
                # REQUIRE: LOGIN FILESYSTEMS
                # KEYWORD: shutdown
                #
                # @WRITTEN@: the jails of the sites' PHP (@CONF@/daemoxcp_php*.conf), started with the
                # server. A service of their own, so that jail_enable and jail_list stay yours.

                . /etc/rc.subr

                name=@NAME@
                rcvar=@NAME@_enable
                load_rc_config $name
                : ${@NAME@_enable:="NO"}

                start_cmd=jails_start
                stop_cmd=jails_stop
                status_cmd=jails_status

                jails_all()
                {
                	for f in '@CONF@'/daemoxcp_php[0-9]*.conf; do
                		[ -f "$f" ] && /usr/bin/basename "$f" .conf
                	done
                }

                jails_up()
                {
                	/usr/sbin/jls -j "$1" jid >/dev/null 2>&1
                }

                jails_start()
                {
                	rc=0
                	for j in $(jails_all); do
                		jails_up "$j" || /usr/sbin/service jail onestart "$j"
                		jails_up "$j" || rc=1
                	done
                	return $rc
                }

                jails_stop()
                {
                	for j in $(jails_all); do
                		! jails_up "$j" || /usr/sbin/service jail onestop "$j"
                	done
                }

                jails_status()
                {
                	rc=0
                	for j in $(jails_all); do
                		if jails_up "$j"; then echo "$j is running."; else echo "$j is not running."; rc=1; fi
                	done
                	return $rc
                }

                run_rc_command "$1"
                """.replace("@NAME@", NAME).replace("@CONF@", confDir).replace("@WRITTEN@", Product.WRITTEN);
    }

    /** The service there and turned on: null, or why not. Turned off by hand it stays off, unless a jail is being made. */
    static String install(boolean enable) {
        try {
            boolean isNew = !Files.isRegularFile(script);
            // The switch first: cut between the two (the power gone), a service that is there and off would look turned off
            // by hand, and at the next start of the server no jail would start.
            if (isNew || enable) {
                Shell.Result r = PhpJails.run(LIMIT, "/usr/sbin/sysrc", NAME + "_enable=YES");
                if (!r.success()) return "rc.conf was not changed: " + r.outputTrim();
            }
            if (isNew || !Files.readString(script, StandardCharsets.UTF_8).equals(text(PhpJails.confDir)))
                AtomicReplace.text(script, text(PhpJails.confDir), "rwxr-xr-x");
            return null;
        } catch (IOException e) {
            return "its service was not written: " + e.getMessage();
        }
    }

    /** With the last PHP jail its service goes too. */
    static void removeIfUnused() throws IOException {
        if (!PhpJails.present().isEmpty() || !Files.exists(script)) return;
        Files.deleteIfExists(script);
        PhpJails.run(LIMIT, "/usr/sbin/sysrc", "-x", NAME + "_enable");
    }

    /**
     * At the panel's start. A service that is not there yet waits for the end of the update that brings it: the program
     * that runs an update is the one of the version before, and that of 1.0.6 and older takes a service it did not find
     * at the beginning for something gone wrong, and goes back (30/12/2026, 1.0.6 on a server with PHP jails).
     */
    static void atStart() {
        if (PhpJails.present().isEmpty()) return;
        if (Files.isRegularFile(script) || !underWay.getAsBoolean()) {
            migrate();
            return;
        }
        LOGGER.info("[PhpJailsService] the PHP jails get a service of their own once this update is over");
        Thread.ofPlatform().daemon().name("php-jails-service").start(() -> {
            try {
                while (underWay.getAsBoolean()) Thread.sleep(every.toMillis());
                migrate();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Throwable t) {
                LOGGER.warning("[PhpJailsService] the PHP jails start at boot as before: " + t.getMessage());
            }
        });
    }

    /**
     * The service for the jails that are there already, and their names out of jail_list. What
     * starts at the next boot does not change: where only the PHP jails were in the list nothing else started, so
     * nothing else starts now, and jail_enable goes back to FreeBSD's default.
     */
    static void migrate() {
        if (PhpJails.present().isEmpty()) return;
        String refused = install(false);
        if (refused != null) {
            LOGGER.warning("[PhpJailsService] the PHP jails start at boot as before: " + refused);
            return;
        }
        String list = PhpJails.run(LIMIT, "/usr/sbin/sysrc", "-n", "jail_list").outputTrim();
        List<String> others = others(list);
        if (others == null) return;
        if (!others.isEmpty()) {
            Shell.Result r = PhpJails.run(LIMIT, "/usr/sbin/sysrc", "jail_list=" + String.join(" ", others));
            if (r.success()) LOGGER.info("[PhpJailsService] DONE: the PHP jails start with their own service; jail_list has only the others: " + String.join(" ", others));
            else LOGGER.warning("[PhpJailsService] jail_list was not changed: " + r.outputTrim());
            return;
        }
        // First the switch: between the two lines an empty list with the switch on would start every jail.
        if (!out("jail_enable") || !out("jail_list")) LOGGER.warning("[PhpJailsService] jail_enable and jail_list were not taken out of rc.conf");
        else LOGGER.info("[PhpJailsService] DONE: the PHP jails start with their own service; jail_enable and jail_list are FreeBSD's defaults again"
                + (Files.exists(jailConf) ? ". The jails of " + jailConf + " did not start with the server, and still do not: \"sysrc jail_enable=YES\" starts them all" : ""));
    }

    /** The value taken out of rc.conf; also when an earlier start, cut between the two, had taken it out already. */
    private static boolean out(String name) {
        Shell.Result r = PhpJails.run(LIMIT, "/usr/sbin/sysrc", "-x", name);
        return r.success() || r.output().contains("unknown variable");
    }

    /** jail_list without the PHP jails; null when none of them is in it. Pure. */
    static List<String> others(String list) {
        List<String> out = new ArrayList<>();
        boolean ours = false;
        for (String name : list == null ? new String[0] : list.strip().split("\\s+"))
            if (name.matches("daemoxcp_php[0-9]+")) ours = true;
            else if (!name.isEmpty()) out.add(name);
        return ours ? out : null;
    }
}
