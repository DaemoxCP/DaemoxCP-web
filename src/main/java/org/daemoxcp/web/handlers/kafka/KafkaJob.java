package org.daemoxcp.web.handlers.kafka;

import org.json.JSONObject;

// Kafka Background Job class
public class KafkaJob {
    public String id;
    public String type; // what the job does: delete_connector, migration, os_patch, site_make...
    /** Read by other threads (the restart asks whether a job runs, RunningWork): volatile. */
    public volatile String status; // pending, running, completed, error
    public String targetName; // connector name or description
    public int totalSteps;
    public int currentStep;
    public int progressPercent;
    public long startTime;
    public long endTime;
    public StringBuilder consoleLog = new StringBuilder();
    public String errorMessage;
    public JSONObject result; // Final result data

    public KafkaJob(String id, String type, String targetName) {
        this.id = id;
        this.type = type;
        this.targetName = targetName;
        this.status = "pending";
        this.startTime = System.currentTimeMillis();
        this.totalSteps = 0;
        this.currentStep = 0;
        this.progressPercent = 0;
        this.result = new JSONObject();
    }

    public synchronized void appendLog(String line) {
        consoleLog.append("[").append(new java.text.SimpleDateFormat("HH:mm:ss").format(new java.util.Date())).append("] ");
        consoleLog.append(line).append("\n");
        // Keep only last 300 lines
        String[] lines = consoleLog.toString().split("\n");
        if (lines.length > 300) {
            consoleLog = new StringBuilder();
            for (int i = lines.length - 300; i < lines.length; i++) {
                consoleLog.append(lines[i]).append("\n");
            }
        }
    }

    /**
     * The job ended by an exception: said by its kind (ExchangeHelpers.failure), in its state and its log; its text,
     * which may hold a path or a command's output, only in the panel's log (rule r19). Until 06/12/2026 the page got it.
     */
    public void failed(Exception e) {
        status = "error";
        errorMessage = org.daemoxcp.web.webserver.ExchangeHelpers.failure(e);
        endTime = System.currentTimeMillis();
        appendLog(errorMessage);
    }

    public void setProgress(int current, int total) {
        this.currentStep = current;
        this.totalSteps = total;
        this.progressPercent = total > 0 ? (int) Math.round((current * 100.0) / total) : 0;
    }

    public JSONObject toJson() {
        JSONObject json = new JSONObject();
        json.put("id", id);
        json.put("type", type);
        json.put("status", status);
        json.put("targetName", targetName);
        json.put("totalSteps", totalSteps);
        json.put("currentStep", currentStep);
        json.put("progressPercent", progressPercent);
        json.put("startTime", startTime);
        json.put("endTime", endTime);
        // In seconds, as its name says: until 21/12/2026 it held milliseconds and the pages divided by 1000
        json.put("elapsedSeconds", ((endTime > 0 ? endTime : System.currentTimeMillis()) - startTime) / 1000);
        json.put("consoleLog", consoleLog.toString());
        json.put("errorMessage", errorMessage != null ? errorMessage : "");
        if (result != null) json.put("result", result);
        return json;
    }

    /**
     * The first of these jobs still running, described for the restart's refusal ({@code RunningWork}), or null.
     * The registries that keep these jobs hand it to {@code RunningWork.watch}.
     */
    public static String firstRunning(java.util.Collection<KafkaJob> jobs) {
        long now = System.currentTimeMillis();
        for (KafkaJob j : jobs)
            if (org.daemoxcp.web.system.RunningWork.running(j.status, j.startTime, now))
                return org.daemoxcp.web.system.RunningWork.described(j.targetName, j.id);
        return null;
    }
}
