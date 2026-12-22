package org.daemoxcp.web.system;

import org.daemoxcp.web.util.Shell;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Kafka's data emptied and formatted again (KRaft), for the full reset, as the kafka user (28/11/2026, security
 * review, group B).
 *
 * <p>Until then root ran {@code rm -rf /var/db/kafka/*}, {@code kafka-storage.sh format} and then
 * {@code chown -R kafka:kafka /var/db/kafka}: root working in a folder the kafka user writes, and a chown -R that acts
 * on every hard link there (FreeBSD lets a user hard-link a file of root's on the same file system: /var/db and /etc
 * are on the same one). None of it needs root: the folder is kafka's, kafka-storage.sh reads server.properties through
 * the group kafka (root:kafka 0640) and writes only in the folder. So all three run as kafka (RunAs), and nothing
 * needs a chown after.
 */
public final class KafkaStorage {

    private KafkaStorage() {}

    static Path data = Path.of("/var/db/kafka");
    static final String STORAGE = "/usr/local/share/java/kafka/bin/kafka-storage.sh";
    static final String CONFIG = "/usr/local/etc/kafka/server.properties";
    static final String KAFKA = "kafka";

    /** What kafka-storage.sh gets after the drop to kafka: its home, its logs in Kafka's folder. */
    static Map<String, String> environment() {
        Map<String, String> env = new TreeMap<>();
        env.put("PATH", RunAs.PATH);
        env.put("LANG", "C.UTF-8");
        env.put("HOME", "/usr/local/kafka");
        env.put("LOG_DIR", "/var/log/kafka");
        return env;
    }

    /** Empties the data folder and formats it again as kafka: the new cluster id. IOException with the reason. */
    public static String wipeAndFormat() throws IOException {
        ensureFolder();
        // Everything in the folder, dot files too (rm -rf /var/db/kafka/* left .lock), the folder itself kept.
        Shell.Result wipe = RunAs.runIn(Duration.ofMinutes(5), KAFKA, KAFKA, "/", environment(),
                "/usr/bin/find", data.toString(), "-mindepth", "1", "-delete");
        List<String> left = content();
        if (!left.isEmpty())
            throw new IOException("as kafka, " + data + " could not be emptied (" + String.join(", ", left) + "): " + wipe.outputTrim());
        Shell.Result id = RunAs.runIn(Duration.ofMinutes(2), KAFKA, KAFKA, "/", environment(), STORAGE, "random-uuid");
        String clusterId = id.outputTrim();
        if (!id.success() || !clusterId.matches("[A-Za-z0-9_-]{16,32}"))
            throw new IOException("kafka-storage.sh random-uuid did not return a valid id: " + clusterId);
        Shell.Result format = RunAs.runIn(Duration.ofMinutes(3), KAFKA, KAFKA, "/", environment(),
                STORAGE, "format", "--standalone", "-t", clusterId, "-c", CONFIG);
        if (!format.success()) throw new IOException("kafka-storage.sh format, as kafka: " + format.outputTrim());
        return clusterId;
    }

    /** The data folder kafka's, made by root if it is missing (root makes it, nobody else's file is touched). */
    static void ensureFolder() throws IOException {
        if (Files.isSymbolicLink(data)) throw new IOException(data + " is a link");
        if (Files.isDirectory(data, LinkOption.NOFOLLOW_LINKS)) return;
        Files.createDirectory(data);
        // kafka's alone, whatever umask the panel runs with (ServiceDataFolders).
        Files.setPosixFilePermissions(data, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
        var lookup = data.getFileSystem().getUserPrincipalLookupService();
        PosixFileAttributeView view = Files.getFileAttributeView(data, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        view.setOwner(lookup.lookupPrincipalByName(KAFKA));
        view.setGroup(lookup.lookupPrincipalByGroupName(KAFKA));
    }

    /** The names left in the data folder. */
    static List<String> content() throws IOException {
        List<String> out = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(data)) {
            for (Path p : ds) out.add(p.getFileName().toString());
        }
        return out;
    }
}
