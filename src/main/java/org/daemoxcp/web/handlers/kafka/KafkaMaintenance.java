package org.daemoxcp.web.handlers.kafka;

/**
 * What the parts of Kafka's maintenance share: where the move's backups are and the latest of them, the installation
 * script. The parts are {@link KafkaSnapshots} (the snapshot's progress, the orphan
 * topics), {@link KafkaMigrationChecks} (the checks before and after the move to KRaft), {@link KafkaMigration} (the
 * move), {@link KafkaUpgrade} (the upgrade to Kafka 4) and {@link KafkaRemoval} (the full reset, the uninstall).
 *
 * <p>Actions of {@link KafkaApi}, answered from its table (CLASS-SPLIT.md, stages 3 and 4).
 */
final class KafkaMaintenance {

    private KafkaMaintenance() {}

    /** Where the connectors' configurations are saved before the move, one folder per backup (DebeziumUser). */
    static final String MIGRATION_BACKUP_ROOT = org.daemoxcp.web.system.DebeziumUser.BACKUP_ROOT;
    /** The script that installs Kafka, run again by the move and checked before it. */
    static final String INSTALL_SCRIPT = "./install_scripts/install_kafka.sh";

    /**
     * The latest of the move's backups (their names are their times: the last by name), or "" if there is none. Read in
     * Java (until 06/12/2026 ls and tail through sh -c); the folder is root's. Only folders named by a time: one being
     * made has a hidden name of its own until it is whole (KafkaMigration), and is never the latest.
     */
    static String latestMigrationBackup() {
        String latest = "";
        try (var dirs = java.nio.file.Files.newDirectoryStream(KafkaServices.file(MIGRATION_BACKUP_ROOT))) {
            for (java.nio.file.Path d : dirs) {
                String name = d.getFileName().toString();
                if (name.matches(KafkaMigration.STAMP_NAME) && java.nio.file.Files.isDirectory(d, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                        && name.compareTo(latest) > 0) latest = name;
            }
        } catch (java.io.IOException e) {
            return "";
        }
        return latest.isEmpty() ? "" : MIGRATION_BACKUP_ROOT + "/" + latest;
    }
}
