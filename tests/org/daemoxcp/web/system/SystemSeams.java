package org.daemoxcp.web.system;

import java.nio.file.Path;
import java.util.List;

/**
 * The seams of this package's classes that tests of other packages set: KafkaUninstall's commands, files and live
 * services, where PackageQueue keeps its list, MySQL's TLS folder and certbot's challenges. A test of a handler that can
 * start the uninstall, write the list or write MySQL's certificates sets them first, so that not even a fault planted in
 * the handler can take the VM's Kafka away, leave a list in /var/db that the panel's next start would act on, or change
 * the VM's certificates.
 */
public final class SystemSeams {

    private SystemSeams() {}

    /**
     * KafkaUninstall made harmless: every command recorded in {@code commands} and refused (exit 1), but for "pkg info
     * -e kafka", which says the package is there: its removal refused, the uninstall stops at its step 4, before any
     * folder, /etc/hosts, the kafka user or the panel's secrets. The paths under {@code root}, no connector, no MySQL
     * user, no process.
     */
    public static void uninstallFaked(Path root, List<String> commands) {
        KafkaUninstall.root = root;
        KafkaUninstall.runner = (timeout, cmd) -> {
            commands.add(String.join(" ", cmd));
            return new org.daemoxcp.web.util.Shell.Result(String.join(" ", cmd).equals("pkg info -e kafka") ? 0 : 1, "", false, List.of(cmd));
        };
        KafkaUninstall.live = new KafkaUninstall.Live() {
            @Override public List<String> connectors() { return List.of(); }
            @Override public boolean deleteWithItsUser(String connector) { commands.add("delete " + connector); return false; }
            @Override public int dropConnectorUsers() { return 0; }
            @Override public int endLeftovers() { return 0; }
        };
    }

    /**
     * MySQL's TLS folder (MysqlSslDir, and MysqlCrl inside it) moved to a test's folder; the one it had before. A test of
     * the MySQL TLS page sets it first: the VM's certificates, its CRL and Debezium's files are never written.
     */
    public static Path mysqlSslDirAt(Path dir) {
        Path before = MysqlSslDir.dir;
        MysqlSslDir.dir = dir;
        return before;
    }

    /** Where certbot's challenges are kept (CertbotChallenge); the one it had before. */
    public static Path certbotChallengesAt(Path dir) {
        Path before = CertbotChallenge.root;
        CertbotChallenge.root = dir;
        return before;
    }

    /** Where PackageQueue keeps the list of the packages a job unlocked; the one it had before. */
    public static Path packageListAt(Path file) {
        Path before = PackageQueue.list;
        PackageQueue.list = file;
        return before;
    }
}
