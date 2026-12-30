package org.daemoxcp.web.system;

import org.daemoxcp.web.util.FileText;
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

    /** The panel's never-banned addresses are never banned here either ({@code never}: LoginGuard's). Pure. */
    static String jailText(java.util.List<String> never) {
        return "# " + Product.WRITTEN + ": it goes away with the FTP server.\n[" + JAIL + "]\nenabled = true\nfilter = " + JAIL + "\n"
                + "logpath = " + FtpJail.logs.resolve("sign-in.log") + "\nlogtimezone = UTC\nbackend = polling\n"
                + "maxretry = 10\nfindtime = 900\nbantime = 3600\n"
                + (never.isEmpty() ? "" : "ignoreip = " + String.join(" ", never) + "\n")
                + "action = pf[name=" + JAIL + ", port=\"" + FtpJail.PORT + " " + FtpJail.DATA_FROM + ":" + FtpJail.DATA_TO + "\"]\n";
    }

    static void ensure(PhpJails.Log log) {
        try {
            if (!Files.isDirectory(etc.resolve("filter.d")) || !Files.isDirectory(etc.resolve("jail.d"))) return;
            java.util.List<String> never = neverBanned.get();
            // fail2ban did not say its list: the one this jail has stays, never an empty one in its place.
            if (never == null) never = written();
            java.util.List<String> all = never;
            boolean changed = Redrawn.tend(filterFile()) | Redrawn.tend(jailFile(all));
            if (changed) reload(log);
        } catch (IOException e) {
            LOGGER.log(org.daemoxcp.web.util.LinkTarget.level(e), "[FtpGuard] fail2ban's files not written: " + e.getMessage());
        }
    }

    static java.util.function.Supplier<java.util.List<String>> neverBanned = LoginGuard::never;

    /** The never-banned addresses this jail's file has now. */
    private static java.util.List<String> written() throws IOException {
        java.util.List<String> v = Files.isRegularFile(jail()) ? JailSection.value(FileText.read(jail()), JAIL, "ignoreip") : null;
        return v == null ? java.util.List.of() : java.util.Arrays.stream(String.join(" ", v).split("\\s+")).filter(a -> !a.isEmpty()).toList();
    }

    /** The Fail2ban page changed the never-banned addresses: this jail too, when the FTP server is on. */
    static void neverChanged() {
        if (Files.isRegularFile(jail())) ensure(line -> LOGGER.info("[FtpGuard] " + line));
    }

    static void remove(PhpJails.Log log) {
        try {
            HandEdits.putAside(Redrawn.place(filterFile()));
            HandEdits.putAside(Redrawn.place(jailFile(written())));
            if (Files.deleteIfExists(jail()) | Files.deleteIfExists(filter())) reload(log);
            Redrawn.forget("ftp-ban-filter");
            Redrawn.forget("ftp-ban-jail");
        } catch (IOException e) {
            LOGGER.warning("[FtpGuard] fail2ban's files not removed: " + e.getMessage());
        }
    }

    private static Redrawn.File filterFile() { return new Redrawn.File("ftp-ban-filter", filter(), FtpGuard::filterText, Redrawn.plain(filter())); }

    /** Up to 1.0.6 it said nothing of the never-banned addresses. */
    private static Redrawn.File jailFile(java.util.List<String> never) {
        return new Redrawn.File("ftp-ban-jail", jail(), () -> jailText(never), Redrawn.plain(jail())).older(() -> jailText(java.util.List.of()));
    }

    /** For the page, with the FTP server on. */
    static java.util.List<HandEdits.Place> places() throws IOException {
        if (!Files.isDirectory(etc.resolve("filter.d")) || !Files.isDirectory(etc.resolve("jail.d"))) return java.util.List.of();
        java.util.List<String> never = neverBanned.get();
        return java.util.List.of(Redrawn.place(filterFile()), Redrawn.place(jailFile(never == null ? written() : never)));
    }

    private static void reload(PhpJails.Log log) {
        if (!Shell.run(Duration.ofSeconds(20), "/usr/sbin/service", "fail2ban", "status").success()) return;
        Shell.Result r = Shell.run(Duration.ofSeconds(60), Fail2ban.CLIENT, "reload");
        log.line(r.success() ? "== fail2ban reads the FTP sign-in" : "fail2ban did not reload: " + r.outputTrim());
        if (!r.success()) LOGGER.warning("[FtpGuard] fail2ban did not reload: " + r.outputTrim());
    }
}
