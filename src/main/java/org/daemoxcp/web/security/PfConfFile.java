package org.daemoxcp.web.security;

import org.daemoxcp.web.system.AtomicReplace;
import org.daemoxcp.web.util.DiskCopy;
import org.daemoxcp.web.util.FileText;
import org.daemoxcp.web.util.Shell;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;

/**
 * /etc/pf.conf replaced in one way only, as in DaemoxCP Mail (#320). Until 18/12/2026 its two writers did it each in its
 * own way: PfPolicy checked the new text with pfctl and moved it in place, but its way back wrote the old text over
 * pf.conf in place; Fail2ban wrote the anchor in place, and when pf then refused to load the file it left it there, so
 * at the next boot pf would refuse it again and leave every port open.
 *
 * <p>Here the new text is written next to pf.conf ({@link AtomicReplace}: a name nobody can guess, synced, with the
 * owner, group and mode pf.conf has) and read by {@code pfctl -nf}; only if pfctl accepts it is the text of before copied
 * aside (a folder only root reads) and pf.conf replaced, in one step. If pf then refuses to load it, the text of before
 * goes back the same way and is loaded.
 */
public final class PfConfFile {

    /** pfctl; the tests put a stand-in that checks with the real one and records the loads. */
    static String pfctl = "/sbin/pfctl";
    /** Where the copies of the pf.conf of before go; the tests put their own. */
    static Path backups = PfPolicy.BACKUPS;
    static final Duration LIMIT = Duration.ofSeconds(30);
    /** The names of Fail2ban's old test copies: "." + the product's name + "-pf." + digits + ".test". */
    static final java.util.regex.Pattern OLD_TEST_COPIES = java.util.regex.Pattern.compile(
            "\\." + java.util.regex.Pattern.quote(org.daemoxcp.web.system.Product.SLUG) + "-pf\\.[0-9]{1,20}\\.test");
    /** The mode of a pf.conf that did not exist: the one PfPolicy always gave it. */
    static final String NEW_MODE = "rw-r--r--";

    private PfConfFile() {}

    /** What replace() did: the copy of the pf.conf of before (null if there was none), or why it did not. */
    public record Replaced(Path backup, String refused) {
        public boolean done() { return refused == null; }
    }

    /** Replaces conf with next if pfctl accepts it; when it does not, conf is not touched and no copy is made. */
    public static Replaced replace(Path conf, String next) throws IOException {
        String theirs = conf.equals(PfPolicy.pfConf) ? PfPolicy.theirFile() : null;
        if (theirs != null) return new Replaced(null, "pf reads its rules from " + theirs + " (pf_rules in rc.conf), not from " + conf);
        // The test copies Fail2ban made next to pf.conf until 18/12/2026, left by a test stopped half way (a kill, a
        // power cut): it removed them itself before each test, and nothing else would now.
        AtomicReplace.removeLeftovers(conf.toAbsolutePath().getParent(), OLD_TEST_COPIES, java.time.Instant.now());
        String before = Files.isRegularFile(conf) ? FileText.read(conf) : null;
        Path[] backup = new Path[1];
        String refused = AtomicReplace.textKeepingRightsIf(conf, next, NEW_MODE, tmp -> {
            Shell.Result check = Shell.run(LIMIT, pfctl, "-nf", tmp.toString());
            if (!check.success())
                return check.timedOut() ? "pfctl -nf did not answer in " + LIMIT.toSeconds() + " s"
                        : check.outputTrim().isEmpty() ? "pfctl -nf exited with " + check.exitCode() : check.outputTrim();
            if (before != null && !before.equals(next)) backup[0] = backup(conf, before);
            // The panel's own file stays the panel's; to somebody else's only what they asked for is added.
            if ((before == null || PfPolicy.panels(before)) && conf.equals(PfPolicy.pfConf)) PfWritten.add(next);
            return null;
        });
        return new Replaced(refused == null ? backup[0] : null, refused);
    }

    /** Puts before back in conf, in one step, keeping its rights: it is what was there, so pfctl is not asked. */
    public static void putBack(Path conf, String before) throws IOException {
        AtomicReplace.textKeepingRights(conf, before, NEW_MODE);
        if (conf.equals(PfPolicy.pfConf)) PfWritten.settle(before);
    }

    /**
     * Loads conf into pf, if pf is enabled (a disabled pf reads it when it starts); if pf refuses it, puts before back
     * and loads that. Null if loaded or pf is disabled, otherwise pf's answer to the new file.
     */
    public static String loadOrPutBack(Path conf, String before) throws IOException {
        Shell.Result load = enabled() ? Shell.run(LIMIT, pfctl, "-f", conf.toString()) : null;
        if (load == null || load.success()) {
            if (conf.equals(PfPolicy.pfConf)) PfWritten.settle(FileText.read(conf));
            return null;
        }
        putBack(conf, before);
        Shell.run(LIMIT, pfctl, "-f", conf.toString());
        return load.timedOut() ? "pfctl -f did not answer in " + LIMIT.toSeconds() + " s"
                : load.outputTrim().isEmpty() ? "pfctl -f exited with " + load.exitCode() : load.outputTrim();
    }

    /**
     * pfctl talks to the kernel through /dev/pf: without the module not even the syntax test starts. Loading it applies no
     * rule (pf loaded and off does not look at the traffic).
     */
    static void module() {
        if (!Shell.run(Duration.ofSeconds(10), "kldstat", "-q", "-m", "pf").success())
            Shell.run(Duration.ofSeconds(20), "kldload", "pf");
    }

    /** Why pf refuses these rules, on one line, or "" when it accepts them. Nothing is loaded. */
    static String refused(String text) {
        module();
        Shell.Result r = Shell.runWithInput(LIMIT, text, pfctl, "-nf", "-");
        if (r.success()) return "";
        String said = r.timedOut() ? "pfctl -nf did not answer in " + LIMIT.toSeconds() + " s" : r.outputTrim().replaceAll("\\s*\\R\\s*", "; ");
        return said.isEmpty() ? "pfctl -nf exited with " + r.exitCode() : said.length() > 300 ? said.substring(0, 300) : said;
    }

    /** pf has the panel's rules: its first one closes everything that is not let in. */
    static boolean inForce() {
        return Shell.run(Duration.ofSeconds(15), pfctl, "-sr").output().contains("block drop in all");
    }

    /** pf is enabled: "Status: Enabled" in pfctl -s info, whose exit code is 0 either way. */
    public static boolean enabled() {
        return Shell.run(Duration.ofSeconds(15), pfctl, "-s", "info").output().contains("Status: Enabled");
    }

    /**
     * A copy of the pf.conf being replaced, readable only by root: pf.conf.{UTC time}, with -2, -3... when two
     * replacements fall in the same second (a copy is never written over another).
     */
    static Path backup(Path conf, String current) throws IOException {
        Files.createDirectories(backups);
        Files.setPosixFilePermissions(backups, PosixFilePermissions.fromString("rwx------"));
        String stamp = ZonedDateTime.now(ZoneOffset.UTC).format(DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'"));
        for (int n = 1; n < 100; n++) {
            Path b = backups.resolve(conf.getFileName() + "." + stamp + (n == 1 ? "" : "-" + n));
            try {
                DiskCopy.write(b, org.daemoxcp.web.util.FileText.bytes(current), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            } catch (FileAlreadyExistsException e) {
                continue;
            }
            Files.setPosixFilePermissions(b, PosixFilePermissions.fromString("rw-------"));
            return b;
        }
        throw new IOException("no free name for the copy of " + conf + " in " + backups);
    }
}
