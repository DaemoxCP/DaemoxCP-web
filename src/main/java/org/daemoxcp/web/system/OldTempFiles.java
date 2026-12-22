package org.daemoxcp.web.system;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.UserPrincipalNotFoundException;
import java.util.List;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * At startup: what root left in /tmp and /var/run until 28/11/2026, and what a restart leaves.
 * <ul>
 *   <li>/tmp: the files root wrote there with a fixed name (the MySQL certificate's challenge le-hook-ID.sh,
 *       le-val-ID.txt and le-go-ID; my.cnf's rewrites for MySQL 8.4 my.cnf.panel-84, -84fix and -84add; fail2ban's pf
 *       test daemoxcp-web-pf.test.conf). They are written elsewhere now. Only plain files with exactly those names,
 *       owned by root, never through a link: one of another user is not the panel's and stays, said in the log.</li>
 *   <li>The certificate challenges' folders (CertbotChallenge): none survives a restart.</li>
 *   <li>Kafka's pid files in /var/run and its JVM's folder in /tmp, which the uninstall left (Kafka runs as kafka and
 *       cannot remove its pid files from /var/run): when there is no kafka user any more, and only if they belong to
 *       a user that no longer exists. The uninstall removes them now.</li>
 * </ul>
 * Repeating it changes nothing, and says nothing.
 */
public final class OldTempFiles {

    private static final Logger LOGGER = Logger.getLogger(OldTempFiles.class.getName());

    /** The fixed names root used in /tmp. */
    static final Pattern NAMES = Pattern.compile("le-hook-[0-9a-f]{32}\\.sh|le-val-[0-9a-f]{32}\\.txt|le-go-[0-9a-f]{32}"
            + "|my\\.cnf\\.panel-84(fix|add)?|" + Pattern.quote(Product.SLUG + "-pf.test.conf"));
    static final List<String> KAFKA_PID_FILES = List.of("kafka.pid", "kafka_connect.pid");
    static final String KAFKA_JVM_FOLDER = "hsperfdata_kafka";

    /** Where they are, the owner the panel's files have, and whether a user exists: the tests change them. */
    static Path tmp = Path.of("/tmp");
    static Path varRun = Path.of("/var/run");
    static String owner = "root";
    static Predicate<String> userExists = OldTempFiles::userExists;

    private OldTempFiles() {}

    public static void run() {
        try {
            int files = removeOldTmpFiles();
            int challenges = CertbotChallenge.removeAll();
            int kafka = userExists.test("kafka") ? 0 : removeKafkaLeftovers();
            if (files + challenges + kafka > 0)
                LOGGER.info("[OldTempFiles] DONE: " + files + " files root had left in /tmp, " + challenges
                        + " certificate challenges a restart left, " + kafka + " of Kafka's files its uninstall left");
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "[OldTempFiles] could not remove what root left in /tmp", e);
        }
    }

    /** The plain files of root's with the old fixed names: how many went. */
    static int removeOldTmpFiles() throws IOException {
        int n = 0;
        if (!Files.isDirectory(tmp)) return 0;
        try (DirectoryStream<Path> in = Files.newDirectoryStream(tmp)) {
            for (Path p : in) {
                if (!NAMES.matcher(p.getFileName().toString()).matches()) continue;
                if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                    LOGGER.info("[OldTempFiles] " + p + " kept: not a plain file, the panel never made it");
                    continue;
                }
                String who = Files.getOwner(p, LinkOption.NOFOLLOW_LINKS).getName();
                if (!owner.equals(who)) {
                    LOGGER.info("[OldTempFiles] " + p + " kept: it belongs to " + who + ", not to the panel");
                    continue;
                }
                Files.delete(p);
                n++;
            }
        }
        return n;
    }

    /** Kafka's pid files and JVM folder, when they belong to a user that no longer exists: how many went. */
    static int removeKafkaLeftovers() throws IOException {
        int n = 0;
        for (String f : KAFKA_PID_FILES) {
            Path p = varRun.resolve(f);
            if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) && ownerGone(p)) {
                Files.delete(p);
                n++;
            }
        }
        Path jvm = tmp.resolve(KAFKA_JVM_FOLDER);
        if (Files.isDirectory(jvm, LinkOption.NOFOLLOW_LINKS) && ownerGone(jvm)) {
            try (DirectoryStream<Path> in = Files.newDirectoryStream(jvm)) {
                for (Path p : in) {
                    if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                        LOGGER.info("[OldTempFiles] " + jvm + " kept: " + p.getFileName() + " is not a plain file");
                        return n;
                    }
                }
            }
            try (DirectoryStream<Path> in = Files.newDirectoryStream(jvm)) {
                for (Path p : in) Files.delete(p);
            }
            Files.delete(jvm);
            n++;
        }
        return n;
    }

    /** Owned by a user id with no user: the name the system gives is the number itself. */
    static boolean ownerGone(Path p) throws IOException {
        return Files.getOwner(p, LinkOption.NOFOLLOW_LINKS).getName().matches("[0-9]+");
    }

    static boolean userExists(String name) {
        try {
            FileSystems.getDefault().getUserPrincipalLookupService().lookupPrincipalByName(name);
            return true;
        } catch (UserPrincipalNotFoundException e) {
            return false;
        } catch (IOException e) {
            return true; // cannot tell: nothing is removed
        }
    }
}
