package org.daemoxcp.web.system;

import org.daemoxcp.web.util.Shell;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.logging.Logger;

import static java.nio.file.attribute.PosixFilePermission.GROUP_EXECUTE;
import static java.nio.file.attribute.PosixFilePermission.GROUP_READ;
import static java.nio.file.attribute.PosixFilePermission.GROUP_WRITE;
import static java.nio.file.attribute.PosixFilePermission.OTHERS_EXECUTE;
import static java.nio.file.attribute.PosixFilePermission.OTHERS_READ;
import static java.nio.file.attribute.PosixFilePermission.OTHERS_WRITE;
import static java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE;
import static java.nio.file.attribute.PosixFilePermission.OWNER_READ;

/**
 * Debezium's plugin readable by Kafka Connect again (30/11/2026).
 *
 * <p>Measured on the VM: the panel restarted by upgrade-panel.sh runs with umask 077 until the server restarts, and
 * Kafka's installer, run by the panel's move to KRaft, unpacked the plugin into a folder made with mkdir: 0700, root's.
 * Kafka Connect runs as kafka: it found no connector class ("Failed to find any class that implements Connector"), and
 * no connector could be made until someone changed the folder by hand. The installer now gives the plugin its rights
 * itself (u=rwX,go=rX, whatever the umask); at every start this class gives them back where the installer of before
 * left them so.
 *
 * <p>What it touches: /usr/local/share/kafka, its plugins/ and the whole debezium/ folder below, only what is root's
 * (the installer makes it so), never through a link and never a file with another name somewhere (SafeTree's rule).
 * Each gets read for everyone and, a folder or a program, the right to enter or run; nobody but root keeps the right to
 * write. If anything changed and Kafka Connect is running, it is restarted, with the Kafka turn, so that it reads the
 * plugin: it started while it could not. The second start finds nothing to change and says nothing.
 *
 * <p>The restart is done before the start goes on, and waited for until Connect answers again: the start
 * is longer by Connect's restart, once. In a thread of its own, the panel would say it had started while Connect's port
 * was closed (upgrade-panel.sh, measured on the VM: 127.0.0.1:8083 missing from the state after the first start), and
 * KafkaAuth's look at Kafka, which takes the same turn at every start, comes after it.
 */
public final class DebeziumPluginRights {

    private static final Logger LOGGER = Logger.getLogger(DebeziumPluginRights.class.getName());

    private DebeziumPluginRights() {}

    /** Kafka's shared folder and its plugins, as the installer makes them; a test points them elsewhere. */
    static Path share = Path.of("/usr/local/share/kafka");
    static Path plugins = Path.of("/usr/local/share/kafka/plugins");

    /** The services as this class sees them; a test answers for them. */
    static BooleanSupplier running = () -> Shell.run(Duration.ofSeconds(15), "/usr/sbin/service", "kafka_connect", "status").success();
    /** The stop for sure (KafkaConnectStop), then the start: rc.d's restart waited for ever on a Connect that hung. */
    static BooleanSupplier restart = () -> KafkaConnectStop.stop()
            && Shell.run(Duration.ofSeconds(180), "/usr/sbin/service", "kafka_connect", "start").success();
    /** Connect answers at its root: up and in its group (only KafkaConnect talks to Connect). */
    static BooleanSupplier listens = KafkaConnect::up;
    static Duration pause = Duration.ofSeconds(5);
    /** How long a restarted Connect has to answer on its port. */
    static Duration answerWithin = Duration.ofSeconds(180);

    /** At every start of the panel (RootPartStart.bootRepairs), as root: the rights, then Connect's restart, waited for. */
    public static void ensureAtBoot() {
        List<Path> fixed;
        try {
            fixed = repair();
        } catch (Throwable t) {
            LOGGER.warning("[DebeziumPluginRights] not checked at this start: " + t.getClass().getSimpleName());
            return;
        }
        if (fixed.isEmpty()) return;
        LOGGER.info("[DebeziumPluginRights] DONE: Debezium's plugin readable by Kafka Connect again (" + fixed.size()
                + " folders or files made readable; the installer of before left them root's only under umask 077)");
        try {
            String r = connectAfterRepair();
            if (r == null) return;
            if (r.startsWith("DONE")) LOGGER.info("[DebeziumPluginRights] " + r);
            else LOGGER.warning("[DebeziumPluginRights] " + r);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Throwable e) {
            LOGGER.warning("[DebeziumPluginRights] Kafka Connect not restarted: " + e.getClass().getSimpleName());
        }
    }

    /** The folders and files whose rights were given back; empty when there was nothing to do (or no plugin at all). */
    static List<Path> repair() throws IOException {
        Path debezium = plugins.resolve("debezium");
        List<Path> fixed = new ArrayList<>();
        if (!Files.isDirectory(debezium, LinkOption.NOFOLLOW_LINKS)) return fixed;
        for (Path d : List.of(share, plugins))
            if (Files.isDirectory(d, LinkOption.NOFOLLOW_LINKS)) give(d, true, fixed);
        Files.walkFileTree(debezium, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes a) throws IOException {
                give(dir, true, fixed);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes a) throws IOException {
                // walkFileTree does not follow links: a link is seen as one, and left alone.
                if (a.isRegularFile()) give(file, false, fixed);
                return FileVisitResult.CONTINUE;
            }
        });
        return fixed;
    }

    /** u=rwX,go=rX on one folder or file, if it is root's and has one name; added to {@code fixed} if it changed. */
    private static void give(Path p, boolean folder, List<Path> fixed) throws IOException {
        if (((Integer) Files.getAttribute(p, "unix:uid", LinkOption.NOFOLLOW_LINKS)) != 0) return;
        if (!folder && ((Integer) Files.getAttribute(p, "unix:nlink", LinkOption.NOFOLLOW_LINKS)) != 1) return;
        Set<PosixFilePermission> now = Files.getPosixFilePermissions(p, LinkOption.NOFOLLOW_LINKS);
        Set<PosixFilePermission> want = wanted(now, folder);
        if (want.equals(now)) return;
        Files.setPosixFilePermissions(p, want);
        fixed.add(p);
    }

    /** chmod's u=rwX,go=rX: read for all, the owner writes, X for a folder or what some already run. Pure. */
    static Set<PosixFilePermission> wanted(Set<PosixFilePermission> now, boolean folder) {
        Set<PosixFilePermission> want = EnumSet.of(OWNER_READ, PosixFilePermission.OWNER_WRITE, GROUP_READ, OTHERS_READ);
        if (folder || now.contains(OWNER_EXECUTE) || now.contains(GROUP_EXECUTE) || now.contains(OTHERS_EXECUTE))
            want.addAll(EnumSet.of(OWNER_EXECUTE, GROUP_EXECUTE, OTHERS_EXECUTE));
        want.remove(GROUP_WRITE);
        want.remove(OTHERS_WRITE);
        return want;
    }

    /** After a repair: Kafka Connect restarted, with the Kafka turn, if it is running; what was done, or null. */
    static String connectAfterRepair() throws InterruptedException {
        if (!running.getAsBoolean()) return null;   // when it starts, it reads the plugin
        String turn = "debezium-plugin-rights-" + System.nanoTime();
        boolean taken = false;
        for (int i = 0; i < 40 && !(taken = KafkaOperation.take(turn, org.daemoxcp.web.i18n.I18n.tr("server.kafka.turn.pluginRights")) == null); i++)
            Thread.sleep(Math.max(1, pause.toMillis() * 3));
        if (!taken) return "Kafka Connect NOT restarted: another Kafka operation kept the turn (restart it to load Debezium's plugin)";
        try {
            if (!running.getAsBoolean()) return null;
            if (!restart.getAsBoolean())
                return "Kafka Connect NOT restarted: service kafka_connect restart failed (restart it to load Debezium's plugin)";
            long until = System.nanoTime() + answerWithin.toNanos();
            boolean answers;
            while (!(answers = listens.getAsBoolean()) && System.nanoTime() < until) Thread.sleep(pause.toMillis());
            if (!answers)
                return "Kafka Connect restarted, so that it loads Debezium's plugin, but NOT answering after "
                        + answerWithin.toSeconds() + " seconds (look at service kafka_connect status)";
            return "DONE: Kafka Connect restarted, so that it loads Debezium's plugin, and answering again";
        } finally {
            KafkaOperation.release(turn);
        }
    }
}
