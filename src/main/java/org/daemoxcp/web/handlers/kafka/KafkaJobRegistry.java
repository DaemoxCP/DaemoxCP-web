package org.daemoxcp.web.handlers.kafka;

import java.util.Map;

/**
 * The Kafka jobs that run in the background (a connector deleted, a reset, a cleanup), followed by the pages.
 *
 * <p>Split out of {@link org.daemoxcp.web.webserver.SSLWebServer} (CLASS-SPLIT.md, stage 3).
 */
public final class KafkaJobRegistry {

    private KafkaJobRegistry() {}


    // ============ KAFKA BACKGROUND JOB SYSTEM ============
    // Job tracking for long-running Kafka operations
    public static final Map<String, KafkaJob> kafkaJobs = new java.util.concurrent.ConcurrentHashMap<>();
    // The restart of the server waits for the Kafka jobs (RunningWork). Registered here, with the map: a job is put in it
    // only after this class is initialized, whoever puts it (until stage 4e it was KafkaApi's, built when the server
    // starts, which held only while every job came through KafkaApi's table).
    static { org.daemoxcp.web.system.RunningWork.watch(() -> KafkaJob.firstRunning(kafkaJobs.values())); }
}
