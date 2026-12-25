package org.daemoxcp.web.system;

import org.daemoxcp.web.util.Shell;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.logging.Logger;

/**
 * fail2ban on the FTP sign-in, when fail2ban is installed: whoever is refused too often is kept away from the FTP ports,
 * and from those only: a wrong password in an FTP program must not shut its owner out of the server.
 *
 * <p>Without fail2ban {@link FtpSignIn} counts by itself; this stops the connections too. Its two files are the panel's,
 * apart from jail.local, and go away with the FTP server.
 */
final class FtpGuard {

    private static final Logger LOGGER = Logger.getLogger(FtpGuard.class.getName());

    private FtpGuard() {}

    static final String JAIL = "daemoxcp-ftp";
    static Path etc = Path.of("/usr/local/etc/fail2ban");
    static Path filter() { return etc.resolve("filter.d/" + JAIL + ".conf"); }
    static Path jail() { return etc.resolve("jail.d/" + JAIL + ".conf"); }

    /** The refusals of {@link FtpSignIn}'s log, never its other lines. Pure. */
    static String filterText() {
        return "# " + Product.WRITTEN + ": the refusals of the sites' FTP server.\n[Definition]\n"
                + "failregex = ^\\s*refused: .* from <ADDR>$\n"
                + "ignoreregex =\n"
                + "datepattern = ^%%Y-%%m-%%dT%%H:%%M:%%SZ\n";
    }

    static String jailText() {
        return "# " + Product.WRITTEN + ": it goes away with the FTP server.\n[" + JAIL + "]\nenabled = true\nfilter = " + JAIL + "\n"
                + "logpath = " + FtpJail.logs.resolve("sign-in.log") + "\nlogtimezone = UTC\nbackend = polling\n"
                + "maxretry = 10\nfindtime = 900\nbantime = 3600\n"
                + "action = pf[name=" + JAIL + ", port=\"" + FtpJail.PORT + " " + FtpJail.DATA_FROM + ":" + FtpJail.DATA_TO + "\"]\n";
    }

    static void ensure(PhpJails.Log log) {
        try {
            if (!Files.isDirectory(etc.resolve("filter.d")) || !Files.isDirectory(etc.resolve("jail.d"))) return;
            boolean changed = put(filter(), filterText()) | put(jail(), jailText());
            if (changed) reload(log);
        } catch (IOException e) {
            LOGGER.warning("[FtpGuard] fail2ban's files not written: " + e.getMessage());
        }
    }

    static void remove(PhpJails.Log log) {
        try {
            if (Files.deleteIfExists(jail()) | Files.deleteIfExists(filter())) reload(log);
        } catch (IOException e) {
            LOGGER.warning("[FtpGuard] fail2ban's files not removed: " + e.getMessage());
        }
    }

    private static boolean put(Path f, String text) throws IOException {
        if (Files.isRegularFile(f) && Files.readString(f).equals(text)) return false;
        AtomicReplace.text(f, text, "rw-r--r--");
        return true;
    }

    private static void reload(PhpJails.Log log) {
        if (!Shell.run(Duration.ofSeconds(20), "/usr/sbin/service", "fail2ban", "status").success()) return;
        Shell.Result r = Shell.run(Duration.ofSeconds(60), Fail2ban.CLIENT, "reload");
        log.line(r.success() ? "== fail2ban reads the FTP sign-in" : "fail2ban did not reload: " + r.outputTrim());
        if (!r.success()) LOGGER.warning("[FtpGuard] fail2ban did not reload: " + r.outputTrim());
    }
}
