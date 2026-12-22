package org.daemoxcp.web.handlers.kafka;

import org.daemoxcp.web.i18n.I18n;
import org.json.JSONObject;

/**
 * What takes away: the full reset (the connectors, the topics and the data, the services formatted and started
 * again) and Kafka itself, each in a job.
 *
 * <p>Split out of {@link KafkaMaintenance} (CLASS-SPLIT.md, stage 4); the uninstall's action in the pages' shape
 * (PAGES-SHAPE.md section 7, 06/12/2026).
 */
final class KafkaRemoval {

    private KafkaRemoval() {}

    /** The action "kafka_uninstall_preview": what the uninstall would take away and what stays (KafkaUninstall). */
    static JSONObject actionKafkaUninstallPreview(KafkaCall call) {
        return org.daemoxcp.web.system.KafkaUninstall.preview();
    }

    /**
     * The action "kafka_uninstall" {confirm: "UNINSTALL-KAFKA"}: Kafka taken away in a job, with Kafka's turn (turn[0])
     * and the packages' (it removes packages). The word refused when it is not the one (until 06/12/2026 any value was
     * read as text, and a refusal answered 200); an audit line when it starts.
     */
    static JSONObject actionKafkaUninstall(KafkaCall call) {
        JSONObject response = call.response();
        String[] turn = call.turn();
        if (!"UNINSTALL-KAFKA".equals(call.request().opt("confirm"))) return KafkaApi.refuse(response, 400, I18n.tr("server.common.confirmMissing"));
        String unId = "kafka-uninstall-" + System.currentTimeMillis();
        String pkgBusy = org.daemoxcp.web.system.PackageQueue.take(unId, I18n.tr("server.kafka.turn.uninstall"));
        if (pkgBusy != null) return KafkaApi.refuse(response, 409, pkgBusy);
        KafkaJob unJob = new KafkaJob(unId, "uninstall", I18n.tr("server.kafka.turn.uninstall"));
        KafkaJobRegistry.kafkaJobs.put(unId, unJob);
        KafkaApi.audit(call, "KAFKA_UNINSTALL_STARTED", unId);
        org.daemoxcp.web.system.PackageQueue.start(unId, "kafka-uninstall",
                org.daemoxcp.web.system.KafkaOperation.releasing(turn[0], I18n.withCurrent(() -> runUninstallJob(unJob))));
        turn[0] = null;
        return response.put("success", true).put("jobId", unId).put("async", true);
    }

    /** Kafka taken away, step by step in the job's log (KafkaUninstall). */
    private static void runUninstallJob(KafkaJob job) {
        job.status = "running";
        job.appendLog(I18n.tr("server.kafka.uninstall.title"));
        boolean ok = false;
        try {
            ok = org.daemoxcp.web.system.KafkaUninstall.run(job::appendLog);
        } finally {
            job.progressPercent = 100;
            job.endTime = System.currentTimeMillis();
            if (ok) job.status = "completed";
            else {
                job.errorMessage = I18n.tr("server.kafka.uninstall.failed");
                job.status = "error";
            }
        }
    }

}
