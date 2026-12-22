package org.daemoxcp.web.handlers.sql;

import java.io.File;
import java.util.Map;
import org.daemoxcp.web.webserver.SSLWebServer;

/**
 * The SQL import and export: the folders next to the jar where their files go, and their jobs, which the pages
 * follow.
 *
 * <p>Split out of {@link org.daemoxcp.web.webserver.SSLWebServer} (CLASS-SPLIT.md, stage 3).
 */
public final class SqlJobs {

    private SqlJobs() {}


    // ============== SQL IMPORT SYSTEM ==============

    // Directory for SQL files (relative to JAR directory)
    private static final String SQL_IMPORTS_FOLDER = "sql_imports";

    // Job tracking
    public static final Map<String, SqlImportJob> importJobs = new java.util.concurrent.ConcurrentHashMap<>();

    // ============== SQL EXPORT SYSTEM ==============

    private static final String SQL_EXPORTS_FOLDER = "sql_exports";

    // Export job tracking
    public static final Map<String, SqlExportJob> exportJobs = new java.util.concurrent.ConcurrentHashMap<>();

    /** A job's identifier, as the jobs are given one (UUID.randomUUID): lower-case hexadecimal in its five groups. */
    private static final java.util.regex.Pattern JOB_ID = java.util.regex.Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

    /** How long a finished job stays to be read, and how many finished jobs stay at most (their console logs are kept whole). */
    static final long FINISHED_KEPT_MS = 24L * 60 * 60 * 1000;
    static final int FINISHED_KEPT = 50;

    /**
     * The request's "jobId", when it is a job's identifier; otherwise null, 400 answered (rule r4: refused, never looked
     * up as it came).
     */
    static String jobId(com.sun.net.httpserver.HttpExchange exchange, String rawQuery) throws java.io.IOException {
        return jobIdOrRefuse(exchange, org.daemoxcp.web.webserver.ExchangeHelpers.param(rawQuery, "jobId"));
    }

    /** {@code id} when it is a job's identifier; otherwise null, 400 answered. */
    static String jobIdOrRefuse(com.sun.net.httpserver.HttpExchange exchange, String id) throws java.io.IOException {
        if (id != null && JOB_ID.matcher(id).matches()) return id;
        org.daemoxcp.web.webserver.ExchangeHelpers.fail(exchange, 400, "server.common.badRequest");
        return null;
    }

    /** Whether a job in this state has finished. */
    static boolean finished(String status) {
        return "completed".equals(status) || "completed_with_errors".equals(status) || "error".equals(status) || "cancelled".equals(status);
    }

    /** Whether an export that has not finished writes {@code file}: a dump half made is neither deleted nor given. */
    static boolean writing(java.nio.file.Path file) {
        java.nio.file.Path f = file.toAbsolutePath().normalize();
        for (SqlExportJob j : exportJobs.values())
            if (!finished(j.status) && j.outputFile != null && java.nio.file.Path.of(j.outputFile).toAbsolutePath().normalize().equals(f))
                return true;
        return false;
    }

    /**
     * The finished jobs no page needs any more, forgotten when a new one starts: those finished more than a day ago, and
     * the oldest beyond {@link #FINISHED_KEPT} (until 06/12/2026 every job stayed, with its whole console log, until
     * the panel stopped).
     */
    static void prune(long now) {
        java.util.List<String[]> finished = new java.util.ArrayList<>();
        for (SqlImportJob j : importJobs.values())
            if (finished(j.status)) finished.add(new String[] { "i", j.id, String.valueOf(j.endTime) });
        for (SqlExportJob j : exportJobs.values())
            if (finished(j.status)) finished.add(new String[] { "e", j.id, String.valueOf(j.endTime) });
        finished.sort(java.util.Comparator.comparingLong((String[] f) -> Long.parseLong(f[2])).reversed());
        for (int i = 0; i < finished.size(); i++) {
            String[] f = finished.get(i);
            if (i >= FINISHED_KEPT || now - Long.parseLong(f[2]) > FINISHED_KEPT_MS)
                (f[0].equals("i") ? importJobs : exportJobs).remove(f[1]);
        }
    }

    // Get SQL imports directory path
    public static String getSqlImportsDir() {
        try {
            String jarDir = new File(SSLWebServer.class.getProtectionDomain().getCodeSource().getLocation().toURI()).getParent();
            return jarDir + "/" + SQL_IMPORTS_FOLDER;
        } catch (Exception e) {
            return SQL_IMPORTS_FOLDER;
        }
    }

    public static String getSqlExportsDir() {
        try {
            String jarDir = new File(SSLWebServer.class.getProtectionDomain().getCodeSource().getLocation().toURI()).getParent();
            return jarDir + "/" + SQL_EXPORTS_FOLDER;
        } catch (Exception e) {
            return SQL_EXPORTS_FOLDER;
        }
    }
}
