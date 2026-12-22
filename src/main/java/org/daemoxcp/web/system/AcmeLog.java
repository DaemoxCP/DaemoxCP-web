package org.daemoxcp.web.system;

import org.daemoxcp.web.util.SmallFiles;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.logging.Logger;

/**
 * acme.sh's own log rotated (VHOST-OVERHAUL.md stage 4). acme.sh writes every command's lines, at its debug level, to
 * {@code /var/log/acme.sh.log} (the LOG_FILE of the package's account.conf): about half a megabyte an order, measured on
 * the VM with acme.sh 3.1.6, whose newsyslog line ({@code /usr/local/etc/newsyslog.conf.d/acme.sh.conf}) is commented
 * out: nothing rotated it. A file of the panel's for newsyslog, {@code daemoxcp-acme.conf} next to it, while acme.sh is
 * installed: every night, fourteen kept, compressed, acme's 640 (acme.sh writes it as acme).
 *
 * <p>Not written when the package's own line is in use (the server's owner turned it on: the log rotated once, as they
 * chose), and removed when acme.sh is not installed: newsyslog stops at an unknown owner ("error in config file;
 * unknown user", measured), and every log of the server would then stay as it is. At every start, after acme.sh's
 * package is installed from the site's page, and in the daily round of the renewals (acme.sh removed or put back by
 * hand); the second time, nothing.
 */
public final class AcmeLog {

    private static final Logger LOGGER = Logger.getLogger(AcmeLog.class.getName());

    private AcmeLog() {}

    static Path conf = Path.of("/usr/local/etc/newsyslog.conf.d/daemoxcp-acme.conf");
    /** The package's own newsyslog file, commented out as installed. */
    static Path packageConf = Path.of("/usr/local/etc/newsyslog.conf.d/acme.sh.conf");
    static final String LOG = "/var/log/acme.sh.log";
    static final int KEEP = 14;

    /** newsyslog's file for acme.sh's log. Pure. */
    static String text() {
        return "# Written by DaemoxCP Web: acme.sh's log, rotated every night, " + KEEP + " kept (VHOST-OVERHAUL.md stage 4).\n"
                + "# Not written while the line of acme.sh's package (" + packageConf.getFileName() + ") is in use.\n"
                + "# logfilename\t\t[owner:group]\tmode\tcount\tsize\twhen\tflags\n"
                + LOG + "\t" + AcmeSh.USER + ":" + AcmeSh.USER + "\t640\t" + KEEP + "\t*\t@T00\tJ\n";
    }

    /**
     * True when a line of the text rotates acme.sh's log: its first word is the log's path. A line commented out starts
     * with "#", so its first word never is (a planted fault, 06/12/2026, showed a check for "#" did nothing). Pure.
     */
    static boolean rotates(String text) {
        if (text == null) return false;
        for (String line : text.split("\n")) {
            String t = line.strip();
            if (t.split("\\s+")[0].equals(LOG)) return true;
        }
        return false;
    }

    /** The file as it should be now: true when written or removed, false when it already was. */
    public static synchronized boolean ensure() throws IOException {
        boolean wanted = AcmeSh.installed() && !rotates(SmallFiles.read(packageConf, 64 << 10));
        if (!wanted) return Files.deleteIfExists(conf);
        if (text().equals(SmallFiles.read(conf, 64 << 10))) return false;
        if (!Files.isDirectory(conf.getParent(), LinkOption.NOFOLLOW_LINKS)) Files.createDirectories(conf.getParent());
        AtomicReplace.text(conf, text(), "rw-r--r--");
        return true;
    }

    /** Never an error of its own, only said. */
    public static void ensureQuietly() {
        try {
            if (ensure()) LOGGER.info("[AcmeLog] DONE: " + conf + (Files.exists(conf, LinkOption.NOFOLLOW_LINKS)
                    ? " written: acme.sh's log rotated every night, " + KEEP + " kept" : " removed (acme.sh not installed, or its package's line in use)"));
        } catch (Throwable t) {
            LOGGER.warning("[AcmeLog] " + conf + " not written: " + t.getMessage());
        }
    }
}
