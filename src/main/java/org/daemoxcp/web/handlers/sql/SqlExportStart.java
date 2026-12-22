package org.daemoxcp.web.handlers.sql;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

public class SqlExportStart implements HttpHandler {
    private static final Logger LOGGER = Logger.getLogger(SqlExportStart.class.getName());
    // The restart of the server waits for an export (RunningWork): the handler is built when the server starts.
    static {
        org.daemoxcp.web.system.RunningWork.watch(() -> {
            long now = System.currentTimeMillis();
            for (SqlExportJob j : SqlJobs.exportJobs.values())
                if (org.daemoxcp.web.system.RunningWork.running(j.status, j.startTime, now))
                    return org.daemoxcp.web.system.RunningWork.described(
                            I18n.tr("server.restartLock.sqlExport", java.util.Map.of("database", String.valueOf(j.database))), j.id);
            return null;
        });
    }

    /** The longest body: a database's name and nothing else to read. Beyond it 413, never read further. */
    static final int MAX_BODY = 4096;

    /** mysqldump as the export runs it (MysqlBackup.export); a test puts its own. */
    interface Exporter {
        long export(String database, String password, Path file, java.util.function.Consumer<String> log,
                    java.util.function.Consumer<Process> started) throws Exception;
    }
    static volatile Exporter exporter = org.daemoxcp.web.system.MysqlBackup::export;
    /** MySQL's root password, from the secrets file alone (the work part has no config table: ROOT-REDUCTION.md). */
    static volatile java.util.function.Supplier<String> rootPassword = org.daemoxcp.web.security.PanelSecrets::mysqlRootPassword;

    /**
     * POST {database}, the session's CSRF token in the X-CSRF-Token header: a dump of one of the panel's databases, made
     * by mysqldump in the background, followed with /api/sql/export/status. The line SQL_EXPORT_STARTED says who asked
     * which database. In the pages' shape since PAGES-SHAPE.md: until 06/12/2026 the token came in the body, the body was
     * read whole whatever its size, another method was refused in English without the methods allowed, the dump's whole
     * path and an exception's text went on the page, and no line was written.
     */
    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            if (!ExchangeHelpers.csrf(exchange, sessionId)) return;
            JSONObject request = ExchangeHelpers.request(exchange, MAX_BODY);
            if (request == null) return;
            String database = request.optString("database", "");
            // The name goes into the dump's path and into mysqldump's arguments: a database's name only (never
            // "../x", never "-x", which mysqldump would read as an option).
            if (!org.daemoxcp.web.security.SafeNames.mysqlDatabase(database)) {
                ExchangeHelpers.fail(exchange, 400, "server.dbDelete.badDbName");
                return;
            }
            // Only a database of the panel's list, never one of MySQL's own (security review 01/12/2026, F9): the dump
            // is made as root, and the page's list was the only limit, so a request for "mysql" got every account's
            // password hash, root's included.
            if (org.daemoxcp.web.system.SiteMysqlHost.systemDatabase(database) || Main.dbManager.mysqlUserOfDatabase(database) == null) {
                ExchangeHelpers.fail(exchange, 403, "server.sqlExport.notPanelDatabase");
                return;
            }
            String mysqlPassword = rootPassword.get();
            if (mysqlPassword == null || mysqlPassword.isEmpty()) {
                ExchangeHelpers.fail(exchange, 400, "server.sqlImport.noPassword");
                return;
            }

            // Only root reads the dumps: every database's data is in them (SiteFiles, 26/11/2026). MysqlBackup.export
            // makes their folder root's alone (0700) when it is missing, before the file exists; until 06/12/2026 this
            // page did it a second time first.
            Path folder = Path.of(SqlJobs.getSqlExportsDir());

            // The file's name: database-DD-MM-YYYY-h-H-MMam/pm.sql
            java.time.format.DateTimeFormatter formatter = java.time.format.DateTimeFormatter.ofPattern("dd-MM-yyyy-'h'-h-mma", java.util.Locale.ENGLISH);
            String outputFileName = database + "-" + java.time.LocalDateTime.now().format(formatter).toLowerCase(java.util.Locale.ROOT) + ".sql";

            SqlJobs.prune(System.currentTimeMillis());
            SqlExportJob job = new SqlExportJob(UUID.randomUUID().toString());
            job.database = database;
            job.outputFile = folder.resolve(outputFileName).toString();
            job.status = "running";
            // Two exports of one database in the same minute have one name: the second waits for the first, never two
            // mysqldump writing one file. Looked at and taken in one step, under the jobs' lock.
            synchronized (SqlJobs.exportJobs) {
                if (SqlJobs.writing(Path.of(job.outputFile))) {
                    ExchangeHelpers.fail(exchange, 409, "server.sqlExport.stillRunning");
                    return;
                }
                SqlJobs.exportJobs.put(job.id, job);
            }
            ExchangeHelpers.audit(exchange, sessionId, "SQL_EXPORT_STARTED", "database=" + database + " file=" + outputFileName);

            new Thread(I18n.withCurrent(() -> runExport(job, mysqlPassword))).start();
            ExchangeHelpers.json(exchange, 200, new JSONObject().put("success", true).put("jobId", job.id).put("outputFile", outputFileName));
        }, "POST");
    }

    private void runExport(SqlExportJob job, String password) {
        try {
            job.appendLog("=== " + I18n.tr("server.w.sql.exportStart") + " ===");
            job.appendLog("Database: " + job.database);
            job.appendLog("Output: " + Path.of(job.outputFile).getFileName());
            job.appendLog("");

            // mysqldump in the way shared with database deletion (MysqlBackup):
            // DEFINERs removed for portability, password in the environment and not on the command line.
            job.appendLog(I18n.tr("server.sqlExport.log.definer"));
            long lineCount = exporter.export(job.database, password, Path.of(job.outputFile), job::appendLog, p -> job.process = p);
            job.appendLog(I18n.tr("server.sqlExport.log.lines", java.util.Map.of("n", lineCount)));

            File outputFile = new File(job.outputFile);
            job.fileSize = outputFile.length();
            // The end before the state: who reads "completed" finds the time already there.
            job.endTime = System.currentTimeMillis();
            job.status = "completed";
            job.appendLog("");
            job.appendLog(I18n.tr("server.w.runExport.1"));
            job.appendLog("File: " + Path.of(job.outputFile).getFileName());
            job.appendLog(I18n.tr("server.w.sql.size", java.util.Map.of("s", String.valueOf(job.toJson().getString("fileSizeHuman")))));

        } catch (Exception e) {
            // Said by its kind; its text, which may hold a path, in the log only (rule r19).
            LOGGER.log(Level.WARNING, "SQL export of " + job.database + " failed", e);
            job.errorMessage = ExchangeHelpers.failure(e);
            job.appendLog("");
            job.appendLog(I18n.tr("server.w.runExport.2"));
            job.appendLog(job.errorMessage);
            job.endTime = System.currentTimeMillis();
            job.status = "error";
        }
    }
}
