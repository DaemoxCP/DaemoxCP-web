package org.daemoxcp.web.handlers.sql;

import org.json.JSONObject;

// SQL Export Job class
public class SqlExportJob {
    public String id;
    /** Read by other threads (the restart asks whether a job runs, RunningWork): volatile. */
    public volatile String status; // pending, running, completed, error
    public String database;
    public String outputFile;
    public long startTime;
    public long endTime;
    public long fileSize;
    /** The console's lines, the last {@link #MAX_LINES} (until 06/12/2026 every line mysqldump wrote was kept). */
    private final java.util.ArrayDeque<String> consoleLines = new java.util.ArrayDeque<>();
    static final int MAX_LINES = 500;
    public String errorMessage;
    public Process process;

    public SqlExportJob(String id) {
        this.id = id;
        this.status = "pending";
        this.startTime = System.currentTimeMillis();
    }

    public synchronized void appendLog(String line) {
        for (String part : String.valueOf(line).split("\n", -1)) consoleLines.add(part);
        while (consoleLines.size() > MAX_LINES) consoleLines.removeFirst();
    }

    /** The console as the page shows it, a line each. */
    public synchronized String consoleLog() {
        StringBuilder b = new StringBuilder();
        for (String l : consoleLines) b.append(l).append('\n');
        return b.toString();
    }

    public JSONObject toJson() {
        JSONObject json = new JSONObject();
        json.put("id", id);
        json.put("status", status);
        json.put("database", database);
        // The dump by its name: its folder is the panel's, never the page's (rule r19).
        json.put("outputFile", outputFile == null ? "" : java.nio.file.Path.of(outputFile).getFileName().toString());
        json.put("startTime", startTime);
        json.put("endTime", endTime);
        json.put("fileSize", fileSize);
        json.put("fileSizeHuman", humanReadableSize(fileSize));
        json.put("consoleLog", consoleLog());
        json.put("errorMessage", errorMessage != null ? errorMessage : "");
        long elapsed = (status.equals("completed") || status.equals("error")) ? endTime - startTime : System.currentTimeMillis() - startTime;
        json.put("elapsedTime", formatDuration(elapsed));
        return json;
    }

    private String humanReadableSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        int exp = (int) (Math.log(bytes) / Math.log(1024));
        String pre = "KMGTPE".charAt(exp - 1) + "";
        return String.format("%.1f %sB", bytes / Math.pow(1024, exp), pre);
    }

    private String formatDuration(long ms) {
        long seconds = ms / 1000;
        if (seconds < 60) return seconds + "s";
        long minutes = seconds / 60;
        seconds = seconds % 60;
        if (minutes < 60) return minutes + "m " + seconds + "s";
        long hours = minutes / 60;
        minutes = minutes % 60;
        return hours + "h " + minutes + "m " + seconds + "s";
    }
}
