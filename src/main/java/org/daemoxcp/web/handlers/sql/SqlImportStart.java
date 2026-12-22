package org.daemoxcp.web.handlers.sql;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.security.SafeNames;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;

// ============================================================================================
// SQL IMPORT (/sql_import)
//
// HOW IT MUST WORK: the user uploads a .sql into /home/panel/sql_imports and imports it into a
// database managed by the panel, with a progress bar, for files even of several GB (dumps with
// BLOB, base64, stored procedures).
//
// HOW IT WORKS:
//  1) CONNECTION = ALWAYS as the OWNER USER of the database, NEVER root. Each account requires its
//     own certificate (MysqlAccounts, MYSQL-ACCOUNT-CERTS.md, 19/12/2026), so the import presents
//     that account's certificate (MysqlAccountCert, MysqlClient.connection) over TCP+TLS: the account
//     authenticates, the import stays CONFINED to its database and the objects created belong to the
//     tenant, not to root.
//     The user's password is passed in an option file of its own (MysqlOptionFile, --defaults-extra-file): never
//     on the command line (no mangling of shell characters, no "insecure" warning), and no longer in MYSQL_PWD,
//     deprecated in MySQL 8.4 (29/11/2026).
//  2) NO FALLBACK TO ROOT. In handle() it is checked, BEFORE starting the import: that a user
//     exists for that DB, that the client cert files are there, and (pre-flight probeMysqlAuth)
//     that the user really authenticates. If something is wrong, the import does NOT start and
//     the real error is returned to the caller — it does not fall back to root.
//  3) DEFINER: before the import every DEFINER=`u`@`h` clause is removed from the file, so the
//     routines/triggers/views are recreated with CURRENT_USER (= the app user) and do not fail
//     because of a definer that does not exist on the destination server.
//  4) DELIMITER: if the file contains stored procedures/functions (DELIMITER lines), the direct
//     import `mysql < file` is used (NOT the pipe with pv, which breaks the DELIMITER parsing)
//     and the progress is estimated by monitoring the size of the DB (as the same app user).
//     Otherwise, if `pv` is installed, a pipe with pv for precise progress; otherwise a plain
//     import without a bar.
// ============================================================================================
public class SqlImportStart implements HttpHandler {

    /** The names Files.createTempFile gives the copies without DEFINERs. */
    static final java.util.regex.Pattern CLEANED_COPIES = java.util.regex.Pattern.compile("sql_import_cleaned_[0-9]{1,20}\\.sql");
    // The restart of the server waits for an import (RunningWork): the handler is built when the server starts.
    static {
        org.daemoxcp.web.system.RunningWork.watch(() -> {
            long now = System.currentTimeMillis();
            for (SqlImportJob j : SqlJobs.importJobs.values())
                if (org.daemoxcp.web.system.RunningWork.running(j.status, j.startTime, now))
                    return org.daemoxcp.web.system.RunningWork.described(
                            I18n.tr("server.restartLock.sqlImport", java.util.Map.of("database", String.valueOf(j.database))), j.id);
            return null;
        });
    }

    private static final Logger LOGGER = Logger.getLogger(SqlImportStart.class.getName());

    /** The longest body: a file's name and a database's, nothing else to read. Beyond it 413, never read further. */
    static final int MAX_BODY = 4096;

    /**
     * POST {sqlFile, database}, the session's CSRF token in the X-CSRF-Token header: one file of the imports' folder, by
     * its name, into one of the panel's databases, as that database's own user. The line SQL_IMPORT_STARTED says who
     * imported which file into which database.
     *
     * <p>In the pages' shape since PAGES-SHAPE.md: until 06/12/2026 the token came in the body, the body was read whole
     * whatever its size, the file came as its whole path, another method was refused in English without the methods
     * allowed, an exception's text went on the page (inside a JSON string, not escaped), the copy without DEFINERs stayed
     * in the temporary folder after the import (as big as the dump, until the panel stopped), and no line was written.
     */
    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            if (!ExchangeHelpers.csrf(exchange, sessionId)) return;
            JSONObject request = ExchangeHelpers.request(exchange, MAX_BODY);
            if (request == null) return;
            String sqlFile = request.optString("sqlFile", "");
            String database = request.optString("database", "");
            // Both by their names alone (rule r4: refused, never cleaned): the database goes into mysql's arguments, the
            // file is looked for in the imports' folder and nowhere else.
            if (!SafeNames.mysqlDatabase(database)) {
                ExchangeHelpers.fail(exchange, 400, "server.dbDelete.badDbName");
                return;
            }
            if (!SafeNames.fileName(sqlFile)) {
                ExchangeHelpers.fail(exchange, 400, "server.sqlImport.badName");
                return;
            }

            // IMPORT AUTHENTICATION — NEVER root.
            //
            // The import ALWAYS connects as the OWNER USER of the database, presenting the
            // panel's client certificate. The app users are `user`@'%' and (with the SSL toggle
            // "require client certificate" on) REQUIRE X509: without a client cert they would fail with
            // 1045. By presenting the cert (--ssl-ca/--ssl-cert/--ssl-key) the user authenticates, and
            // the import stays CONFINED to its database, with the objects (routines/triggers/views)
            // owned by the tenant and not by root.
            //
            // No fallback to root: if the user is missing, the certificates are missing or the auth fails,
            // the import STOPS and says why (see the checks below).
            String username = "";
            String password = "";
            // Here or from the work part (ROOT-REDUCTION.md stage 2): the newest user of the database.
            for (JSONObject r : Main.dbManager.mysqlUserRows()) {
                if (database.equals(r.optString("database_name"))) {
                    username = r.optString("username", "");
                    password = org.daemoxcp.web.security.DataCrypto.reveal(r.optString("password", ""));
                    break;
                }
            }
            if (username.isEmpty()) {
                ExchangeHelpers.failText(exchange, 400, I18n.tr("server.sqlImport.noUser", java.util.Map.of("database", database)));
                return;
            }
            // The user as it was saved goes into the mysql command: checked again here, where it is used, whoever wrote
            // it (SafeNames, stage 3 of the privilege separation).
            if (!SafeNames.mysqlUser(username)) {
                LOGGER.warning("[SqlImportStart] SQL import refused: the saved user of " + database + " is not a name the panel gives");
                ExchangeHelpers.failText(exchange, 400, I18n.tr("server.sqlImport.storedName", java.util.Map.of("database", database)));
                return;
            }

            // Pre-flight checks
            // 1. Check if mysql client is available
            if (!checkCommand("mysql")) {
                ExchangeHelpers.fail(exchange, 400, "server.sqlImport.noClient");
                return;
            }

            // 2. Check if pv is available (required for progress tracking)
            if (!checkCommand("pv")) {
                ExchangeHelpers.fail(exchange, 400, "server.sqlImport.noPv");
                return;
            }

            // 3. Ensure sql_imports directory exists
            Path folder = Path.of(SqlJobs.getSqlImportsDir());
            // Only root reads the files to import: they are databases (SiteFiles, 26/11/2026).
            org.daemoxcp.web.system.SiteFiles.privateFolder(folder);

            // 4. The file: one of the folder's, by its name, a regular file and not a link. Before, any path was
            //    accepted: a file root can read went into the database, and its lines into the errors in the log.
            File file;
            try {
                file = SafeNames.fileIn(folder, sqlFile).toFile();
            } catch (IllegalArgumentException e) {
                ExchangeHelpers.failText(exchange, 404, I18n.tr("server.sqlImport.fileNotFound", java.util.Map.of("file", sqlFile)));
                return;
            }

            // 4b. A file root put there unreadable for the work part (copied in as root, 0600): given to it by the root part,
            //     that one file (WorkOps "take_import_file", ROOT-REDUCTION.md stage 5).
            if (org.daemoxcp.web.util.Shell.inWorkPart() && !file.canRead())
                org.daemoxcp.web.system.WorkOps.call("take_import_file", new JSONObject().put("file", file.getName()));

            // 5. Check password is available
            if (password == null || password.isEmpty()) {
                ExchangeHelpers.fail(exchange, 400, "server.sqlImport.noPassword");
                return;
            }

            // 6. The account as MysqlAccounts' rule says, with its own certificate where the rule wants one (root makes
            //    it when missing): the import connects as that account, with that certificate (MYSQL-ACCOUNT-CERTS.md).
            boolean ready;
            try {
                ready = org.daemoxcp.web.system.MysqlAccounts.ready(username);
            } catch (Exception e) {
                LOGGER.warning("SQL import: whether " + username + " has its own certificate not known: " + e.getClass().getSimpleName());
                ready = false;
            }
            if (!ready) {
                ExchangeHelpers.failText(exchange, 400, I18n.tr("server.sqlImport.noClientCert", java.util.Map.of("user", username)));
                return;
            }

            // 7. Pre-flight: does the user really authenticate with the client cert? If not, MySQL's error code
            //    (expired/invalid cert, password out of sync, REQUIRE not satisfied, ...) instead of starting an import
            //    bound to fail; its whole text in the log.
            String authError = probeMysqlAuth(username, password, database);
            if (authError != null) {
                ExchangeHelpers.failText(exchange, 400, I18n.tr("server.sqlImport.authFailed",
                        java.util.Map.of("user", username, "database", database, "error", authError)));
                return;
            }

            SqlJobs.prune(System.currentTimeMillis());
            SqlImportJob job = new SqlImportJob(UUID.randomUUID().toString());
            job.sqlFile = file.getPath();
            job.database = database;
            job.username = username;
            job.fileSize = file.length();
            job.status = "running";
            SqlJobs.importJobs.put(job.id, job);
            ExchangeHelpers.audit(exchange, sessionId, "SQL_IMPORT_STARTED", "database=" + database + " file=" + file.getName());

            final String finalPassword = password;
            Thread importThread = new Thread(I18n.withCurrent(() -> runImport(job, finalPassword)));
            importThread.setDaemon(true);
            importThread.start();

            ExchangeHelpers.json(exchange, 200, new JSONObject().put("success", true).put("jobId", job.id)
                    .put("message", I18n.tr("server.sqlImport.started")));
        }, "POST");
    }

    /** MySQL's "ERROR 1045 (28000)": an error's code, without its words, which may name a file (rule r19). */
    static final Pattern MYSQL_CODE = Pattern.compile("ERROR \\d+ \\([0-9A-Z]{5}\\)");

    /**
     * Whether the app user gets in presenting the client certificate (REQUIRE X509): null if it does, otherwise what the
     * page says, MySQL's error code (its whole text in the log). The password in an option file of its own (never on the
     * command line, never in MYSQL_PWD). mysql's output read beside the wait, so that a mysql that hangs is stopped
     * after 15 seconds (until 06/12/2026 the output was read to its end first, and the wait never came).
     */
    private static String probeMysqlAuth(String user, String password, String database) {
        try (org.daemoxcp.web.system.MysqlOptionFile options = org.daemoxcp.web.system.MysqlOptionFile.of(password)) {
            org.daemoxcp.web.util.Shell.Result r = org.daemoxcp.web.util.Shell.run(java.time.Duration.ofSeconds(15),
                    org.daemoxcp.web.system.MysqlClient.probe(options.option(), user, database).toArray(new String[0]));
            if (r.timedOut()) return I18n.tr("server.sqlImport.probeTimeout");
            if (r.exitCode() == 0) return null;
            String msg = r.outputTrim();
            if (msg.length() > 64 * 1024) msg = msg.substring(0, 64 * 1024);
            LOGGER.warning("SQL import: " + user + " does not get into " + database + ": " + msg);
            java.util.regex.Matcher m = MYSQL_CODE.matcher(msg);
            return m.find() ? m.group() : "mysql exit code " + r.exitCode();
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "SQL import: the check of " + user + " on " + database + " did not run", e);
            return ExchangeHelpers.failure(e);
        }
    }

    /** A DEFINER clause, in the versioned comment of a trigger or a view first, then alone. */
    private static final Pattern DEFINER_COMMENT = Pattern.compile("/\\*!50017 DEFINER=`[^`]*`@`[^`]*`\\*/\\s*");
    private static final Pattern DEFINER = Pattern.compile("DEFINER=`[^`]*`@`[^`]*`\\s*");

    /**
     * The dump without its DEFINER clauses, written to {@code to}; how many were removed. Read and written as ISO-8859-1,
     * which keeps every byte as it is: a BLOB dumped raw stays as it was (read as UTF-8, as until 06/12/2026, every byte
     * that was not UTF-8 became U+FFFD). The comment's form first, so that one clause is counted once.
     */
    static long withoutDefiners(Path from, Path to, SqlImportJob job) throws IOException {
        long lines = 0;
        long[] removed = { 0 };
        try (BufferedReader reader = Files.newBufferedReader(from, StandardCharsets.ISO_8859_1);
             BufferedWriter writer = Files.newBufferedWriter(to, StandardCharsets.ISO_8859_1)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.contains("DEFINER=")) {
                    line = DEFINER_COMMENT.matcher(line).replaceAll(r -> { removed[0]++; return ""; });
                    line = DEFINER.matcher(line).replaceAll(r -> { removed[0]++; return ""; });
                }
                writer.write(line);
                writer.newLine();
                if (++lines % 100000 == 0)
                    job.appendLog(I18n.tr("server.w.sql.preprocessing", java.util.Map.of("n", String.valueOf(lines))));
            }
        }
        job.appendLog(I18n.tr("server.sqlImport.log.preprocessed", java.util.Map.of("n", lines)));
        return removed[0];
    }

    /** The import itself, in its own thread (package-private for SqlPagesTest: an import that fails on its way). */
    void runImport(SqlImportJob job, String password) {
        Path cleaned = null;
        // The password in an option file for the whole import (the import and the size monitor), removed at its end.
        try (org.daemoxcp.web.system.MysqlOptionFile options = org.daemoxcp.web.system.MysqlOptionFile.of(password)) {
            job.appendLog("info", "=== " + I18n.tr("server.w.sql.importStart") + " ===");
            job.appendLog("File: " + Path.of(job.sqlFile).getFileName());
            job.appendLog("Database: " + job.database);
            job.appendLog(I18n.tr(job.username.equals("root") ? "server.sqlImport.log.userRoot" : "server.sqlImport.log.user", java.util.Map.of("user", job.username)));
            job.appendLog(I18n.tr("server.w.sql.size", java.util.Map.of("s", String.valueOf(job.toJson().getString("fileSizeHuman")))));
            job.appendLog(I18n.tr("server.sqlImport.log.start", java.util.Map.of("time", I18n.dateTime(java.time.ZonedDateTime.now(), true))));
            job.appendLog("");

            boolean hasPv = checkCommand("pv");
            // Stored procedures (DELIMITER lines): the direct import, never the pipe with pv, which breaks their parsing.
            boolean hasDelimiter = org.daemoxcp.web.system.MysqlClient.hasDelimiterLine(Path.of(job.sqlFile));
            if (hasDelimiter) {
                job.appendLog(I18n.tr("server.sqlImport.log.delimiter"));
            } else if (hasPv) {
                job.appendLog(I18n.tr("server.sqlImport.log.pv"));
            } else {
                job.appendLog("warning", I18n.tr("server.sqlImport.log.noPv"));
                job.appendLog(I18n.tr("server.sqlImport.log.noProgress"));
            }

            // The copy without DEFINERs: the routines, triggers and views are made with CURRENT_USER (the app user), not
            // with a definer the destination does not have. In the panel's own temporary folder, readable by it alone,
            // and removed when the import ends, whatever the end.
            job.appendLog(I18n.tr("server.sqlImport.log.definer"));
            // The copies of imports stopped before their end (the panel stopped meanwhile): a whole database each, removed
            // once old, except those of the imports running now (an import reads its copy for hours).
            java.util.Set<Path> inUse = new java.util.HashSet<>();
            for (SqlImportJob other : SqlJobs.importJobs.values()) if (other.cleanedFile != null) inUse.add(other.cleanedFile);
            org.daemoxcp.web.system.AtomicReplace.removeLeftovers(Path.of(System.getProperty("java.io.tmpdir")),
                    CLEANED_COPIES, java.time.Instant.now(), inUse);
            cleaned = Files.createTempFile("sql_import_cleaned_", ".sql");
            job.cleanedFile = cleaned.toAbsolutePath();
            long definers = withoutDefiners(Path.of(job.sqlFile), cleaned, job);
            job.appendLog(I18n.tr("server.sqlImport.log.definersRemoved", java.util.Map.of("n", definers)));

            // The command lines: MysqlClient (TCP to 127.0.0.1, TLS with the client certificate, the user's own account,
            // --binary-mode, utf8mb4, --force), the password in the option file, never on the command line.
            Thread monitorThread = null;
            if (hasDelimiter) {
                job.appendLog(I18n.tr("server.sqlImport.log.direct"));
                job.appendLog("Binary mode + UTF8MB4 + SSL (" + I18n.tr("server.sqlImport.log.blobProcedures") + ")");
                job.process = org.daemoxcp.web.util.Shell.start(new ProcessBuilder(org.daemoxcp.web.system.MysqlClient.importInto(
                        options.option(), job.username, job.database)).redirectInput(cleaned.toFile()).redirectErrorStream(true));
                // The progress estimated from the size of the database, read as the app user every 2 seconds.
                monitorThread = new Thread(() -> monitorSize(job, options.option()), "sql-import-size");
                monitorThread.setDaemon(true);
                monitorThread.start();
            } else if (hasPv) {
                job.appendLog("Binary mode + UTF8MB4 (" + I18n.tr("server.sqlImport.log.blob") + ")");
                // pv into the mysql client as a pipeline of two processes, no shell: pv's percentages come on its standard error.
                java.util.List<Process> pipeline = org.daemoxcp.web.util.Shell.startPipeline(java.util.List.of(
                        new ProcessBuilder(org.daemoxcp.web.system.MysqlClient.pv(cleaned)),
                        new ProcessBuilder(org.daemoxcp.web.system.MysqlClient.importInto(options.option(), job.username, job.database)).redirectErrorStream(true)));
                Process pvProcess = pipeline.get(0);
                job.process = pipeline.get(1);
                Thread percent = new Thread(() -> {
                    try (BufferedReader r = new BufferedReader(new InputStreamReader(pvProcess.getErrorStream()))) {
                        String l;
                        while ((l = r.readLine()) != null) {
                            l = l.trim();
                            if (!l.matches("\\d+")) continue;
                            int pc = Integer.parseInt(l);
                            job.progressPercent = pc;
                            job.bytesProcessed = (long) (job.fileSize * pc / 100.0);
                            long elapsed = System.currentTimeMillis() - job.startTime;
                            if (pc > 0) {
                                job.eta = formatDuration(elapsed * 100 / pc - elapsed);
                                job.speed = formatSpeed(job.bytesProcessed, elapsed);
                            }
                        }
                    } catch (IOException ignored) { /* pv has finished */ }
                }, "sql-import-pv");
                percent.setDaemon(true);
                percent.start();
            } else {
                job.appendLog("Binary mode + UTF8MB4 (" + I18n.tr("server.sqlImport.log.blob") + ")");
                job.process = org.daemoxcp.web.util.Shell.start(new ProcessBuilder(org.daemoxcp.web.system.MysqlClient.importInto(
                        options.option(), job.username, job.database)).redirectInput(cleaned.toFile()).redirectErrorStream(true));
            }

            // mysql's lines, as they come: its errors and warnings (a line of digits alone is a result, not a message).
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(job.process.getInputStream()))) {
                String line;
                while ((line = reader.readLine()) != null)
                    if (!line.trim().isEmpty() && !line.trim().matches("\\d+")) job.appendOutput(line);
            }

            int exitCode = job.process.waitFor();
            if (monitorThread != null) monitorThread.interrupt();
            if (hasDelimiter) job.finish(exitCode, I18n.tr("server.w.runImport.1"), I18n.tr("server.w.sql.duration",
                    java.util.Map.of("d", formatDuration(System.currentTimeMillis() - job.startTime))));
            else job.finish(exitCode, I18n.tr("server.w.runImport.2"), I18n.tr("server.sqlImport.log.duration",
                    java.util.Map.of("duration", formatDuration(System.currentTimeMillis() - job.startTime))));
        } catch (Exception e) {
            // Said by its kind; its text, which may hold a path, in the log only (rule r19).
            LOGGER.log(Level.WARNING, "SQL import into " + job.database + " failed", e);
            job.failed(ExchangeHelpers.failure(e));
        } finally {
            job.cleanedFile = null;
            if (cleaned != null) {
                try {
                    Files.deleteIfExists(cleaned);
                } catch (IOException e) {
                    LOGGER.log(Level.WARNING, "SQL import: the copy without DEFINERs was not removed", e);
                }
            }
        }
    }

    /** The database's size as the import grows it, read as the app user every 2 seconds, for an estimated progress. */
    private void monitorSize(SqlImportJob job, String optionFileOption) {
        try {
            long lastSize = 0;
            long expectedSize = job.fileSize; // the file's size as a rough estimate
            while (job.process.isAlive()) {
                // Its output only, read beside a 10-second wait (Shell): until 18/12/2026 it was read first and then
                // waited for one second, so a mysql that hung stopped the progress for good.
                org.daemoxcp.web.util.Shell.Result size = org.daemoxcp.web.util.Shell.runOutputOnly(java.time.Duration.ofSeconds(10),
                        org.daemoxcp.web.system.MysqlClient.size(optionFileOption, job.username, job.database).toArray(new String[0]));
                {
                    String line = size.outputTrim();
                    if (size.success() && line.matches("\\d{1,18}")) {
                        long currentSize = Long.parseLong(line.trim());
                        if (currentSize != lastSize) {
                            lastSize = currentSize;
                            int percent = (int) Math.min(99, (currentSize * 100) / Math.max(1, expectedSize / 3));
                            job.progressPercent = percent;
                            job.bytesProcessed = currentSize;
                            long elapsed = System.currentTimeMillis() - job.startTime;
                            if (percent > 0 && elapsed > 1000) job.speed = formatSpeed(currentSize, elapsed);
                        }
                    }
                }
                Thread.sleep(2000);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            LOGGER.log(Level.FINE, "SQL import: the size of " + job.database + " not read", e);
        }
    }

    /** The program at its absolute place (MysqlClient): no `which`, no shell (ROOT-REDUCTION.md stage 5). */
    private boolean checkCommand(String cmd) {
        return org.daemoxcp.web.system.MysqlClient.available("pv".equals(cmd) ? org.daemoxcp.web.system.MysqlClient.PV : org.daemoxcp.web.system.MysqlClient.MYSQL);
    }

    private String formatDuration(long millis) {
        if (millis < 0) return "N/A";
        long seconds = millis / 1000;
        long minutes = seconds / 60;
        long hours = minutes / 60;
        seconds = seconds % 60;
        minutes = minutes % 60;
        if (hours > 0) return String.format(java.util.Locale.ROOT, "%dh %dm %ds", hours, minutes, seconds);
        if (minutes > 0) return String.format(java.util.Locale.ROOT, "%dm %ds", minutes, seconds);
        return String.format(java.util.Locale.ROOT, "%ds", seconds);
    }

    private String formatSpeed(long bytes, long millis) {
        if (millis <= 0) return "N/A";
        double bytesPerSecond = bytes * 1000.0 / millis;
        if (bytesPerSecond < 1024) return String.format(java.util.Locale.ROOT, "%.0f B/s", bytesPerSecond);
        if (bytesPerSecond < 1024 * 1024) return String.format(java.util.Locale.ROOT, "%.2f KB/s", bytesPerSecond / 1024);
        if (bytesPerSecond < 1024 * 1024 * 1024) return String.format(java.util.Locale.ROOT, "%.2f MB/s", bytesPerSecond / (1024 * 1024));
        return String.format(java.util.Locale.ROOT, "%.2f GB/s", bytesPerSecond / (1024 * 1024 * 1024));
    }
}
