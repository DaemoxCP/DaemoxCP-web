package org.daemoxcp.web.system;

import org.daemoxcp.web.util.FileText;
import org.daemoxcp.web.util.Shell;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Has FreeBSD newer patches than this server? Asked in two seconds before an installation starts (28/12/2026): PHP's jail
 * starts from the newest patches and may not be newer than the server, and until then a server behind them learned it
 * after nginx was installed and FreeBSD's base downloaded.
 *
 * <p>As freebsd-update does it: the key of the updates, which must have the fingerprint written in
 * /etc/freebsd-update.conf, and the tag of the release's last patch, signed with it. It only reads: nothing is downloaded
 * of the patches, nothing is changed.
 */
final class PatchLook {

    private static final Logger LOGGER = Logger.getLogger(PatchLook.class.getName());
    private static final Pattern PRINT = Pattern.compile("(?m)^\\s*KeyPrint\\s+([0-9a-f]{64})\\s*$");
    private static final Pattern SERVER = Pattern.compile("(?m)^\\s*ServerName\\s+([A-Za-z0-9.-]{1,253})\\s*$");

    static Path config = Path.of("/etc/freebsd-update.conf");

    private PatchLook() {}

    /** The release with its last patch, like 15.1-RELEASE-p4, or "" when it is not known. */
    static String newest(String host) {
        Path work = null;
        try {
            String release = PhpJails.release(host), machine = Shell.run(Duration.ofSeconds(10), "/usr/bin/uname", "-m").outputTrim();
            String conf = FileText.read(config);
            Matcher print = PRINT.matcher(conf), server = SERVER.matcher(conf);
            if (release == null || !machine.matches("[a-z0-9_]{1,20}") || !print.find() || !server.find()) return "";
            AtomicReplace.removeLeftoverFolders(Path.of("/var/tmp"), Pattern.compile("patch-look\\.[0-9]{1,20}"), java.time.Instant.now());
            work = Files.createTempDirectory(Path.of("/var/tmp"), "patch-look.");
            Path key = work.resolve("pub.ssl"), signed = work.resolve("latest.ssl");
            for (Path p : new Path[]{key, signed})
                if (!Shell.run(Duration.ofSeconds(20), "/usr/bin/fetch", "-q", "-T", "8", "-o", p.toString(),
                        "http://" + server.group(1) + "/" + release + "/" + machine + "/" + p.getFileName()).success()) return "";
            if (!print.group(1).equals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(key))))) {
                LOGGER.warning("[PatchLook] the key of FreeBSD's updates has not the fingerprint of " + config + ": not used");
                return "";
            }
            Shell.Result tag = Shell.run(Duration.ofSeconds(10), "/usr/bin/openssl", "pkeyutl", "-pubin", "-inkey", key.toString(), "-verifyrecover",
                    "-in", signed.toString());
            return tag.success() ? OsPatch.target(tag.outputTrim()) : "";
        } catch (IOException | NoSuchAlgorithmException e) {
            LOGGER.fine("[PatchLook] not known: " + e);
            return "";
        } finally {
            remove(work);
        }
    }

    private static void remove(Path work) {
        if (work == null) return;
        try {
            for (String n : new String[]{"pub.ssl", "latest.ssl"}) Files.deleteIfExists(work.resolve(n));
            Files.deleteIfExists(work);
        } catch (IOException e) {
            LOGGER.warning("[PatchLook] " + work + " not removed: " + e.getMessage());
        }
    }
}
