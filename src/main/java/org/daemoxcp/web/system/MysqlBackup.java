package org.daemoxcp.web.system;

import java.io.BufferedReader;
import org.daemoxcp.web.i18n.I18n;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * The copy of a database with mysqldump, in a .sql file that can be reimported.
 *
 * It is used by the SQL Export page and by the deletion of a database (the copy beforehand):
 * a single way of copying, so a single format to read back. The file has no CREATE DATABASE:
 * it is imported into the database you choose, like the exports always were.
 *
 * The root password passes in an option file of its own (MysqlOptionFile), removed when mysqldump has finished: on
 * the command line "ps" would show it to every user of the server, including the sites' PHP, and MYSQL_PWD, used until
 * 29/11/2026, is deprecated in MySQL 8.4.
 */
public final class MysqlBackup {

    private MysqlBackup() {}

    /** The program that dumps: mysqldump; a test puts one that hangs. */
    static volatile String program = MysqlClient.MYSQLDUMP;

    /** How long a dump may run: hours for a big database, and still an end. The tests shorten it. */
    static volatile java.time.Duration limit = java.time.Duration.ofHours(6);

    /** DEFINER=`user`@`host`: removed, so that on import the importing user applies. */
    private static final Pattern DEFINER = Pattern.compile("DEFINER=`[^`]*`@`[^`]*`\\s*");
    private static final Pattern DEFINER_50017 = Pattern.compile("/\\*!50017 DEFINER=`[^`]*`@`[^`]*`\\*/\\s*");

    /**
     * Copies the database into the file. If mysqldump fails it throws IOException with the exit
     * code and its errors; the file stays as it is, and the caller decides whether to remove it.
     *
     * @param log     the progress lines and the warnings of mysqldump; can be null
     * @param started receives the process as soon as it starts (to stop it); can be null
     * @return the lines written
     */
    public static long export(String database, String password, Path file,
                               Consumer<String> log, Consumer<Process> started) throws IOException, InterruptedException {
        try (MysqlOptionFile options = MysqlOptionFile.of(password)) {
            return export(database, options, file, log == null ? r -> { } : log, started);
        }
    }

    private static long export(String database, MysqlOptionFile options, Path file,
                               Consumer<String> write, Consumer<Process> started) throws IOException, InterruptedException {
        // --hex-blob: BLOBs in hexadecimal, that is text that reads back identical;
        // --default-character-set=utf8mb4: the same as the import. The option file first, as mysqldump wants it.
        // MySQL's socket, checked just before to be MySQL's (MysqlLocal): otherwise mysqldump is not started and root's
        // password goes nowhere (security review 01/12/2026).
        java.util.List<String> cmd = new java.util.ArrayList<>(java.util.List.of(program, options.option()));
        cmd.addAll(org.daemoxcp.web.db.MysqlLocal.cliSocket());
        cmd.addAll(java.util.List.of("-u", "root", "--single-transaction", "--routines",
                "--triggers", "--events", "--hex-blob", "--default-character-set=utf8mb4", database));
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(false);
        Process p = org.daemoxcp.web.util.Shell.start(pb);
        if (started != null) started.accept(p);
        // A guard stops mysqldump at its limit, and the reading below ends with it. Until 18/12/2026 nothing did: a
        // dump that hung held the export, or the deletion of a database waiting for its copy, for good.
        java.util.concurrent.atomic.AtomicBoolean late = new java.util.concurrent.atomic.AtomicBoolean();
        Thread guard = Thread.ofVirtual().start(() -> {
            try {
                if (!p.waitFor(limit.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    late.set(true);
                    p.destroyForcibly();
                }
            } catch (InterruptedException ignored) {
                // the dump ended: the guard is no longer needed
            }
        });

        StringBuilder errors = new StringBuilder();
        Thread errorReader = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    synchronized (errors) { if (errors.length() < 4000) errors.append(line).append('\n'); }
                    if (line.contains("Warning")) write.accept("Warning: " + line);
                }
            } catch (IOException ignored) { /* the process has finished */ }
        }, "mysqldump-errors");
        errorReader.setDaemon(true);
        errorReader.start();

        // A dump holds a whole database: only root reads it, from the moment the file exists (SiteFiles,
        // 26/11/2026). Before it was 0644 under /home/panel, readable by every site's PHP.
        if (file.getParent() != null) SiteFiles.privateFolder(file.getParent());
        if (!Files.exists(file, java.nio.file.LinkOption.NOFOLLOW_LINKS))
            Files.createFile(file, java.nio.file.attribute.PosixFilePermissions.asFileAttribute(SiteFiles.FILE_0600));
        else Files.setPosixFilePermissions(file, SiteFiles.FILE_0600);
        long lines = 0;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
             BufferedWriter w = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = r.readLine()) != null) {
                line = DEFINER.matcher(DEFINER_50017.matcher(line).replaceAll("")).replaceAll("");
                w.write(line);
                w.write('\n');
                if (++lines % 10000 == 0) write.accept(I18n.tr("server.copy.processed", java.util.Map.of("n", String.valueOf(lines))));
            }
        } catch (IOException e) {
            p.destroy();
            throw e;
        }
        errorReader.join(5000);
        int output = p.waitFor();
        guard.interrupt();
        if (late.get()) throw new IOException("mysqldump did not end within " + limit.toMinutes() + " minutes");
        if (output != 0) {
            String e;
            synchronized (errors) { e = errors.toString().trim(); }
            throw new IOException("mysqldump exited with code: " + output + (e.isEmpty() ? "" : " (" + e + ")"));
        }
        return lines;
    }
}
