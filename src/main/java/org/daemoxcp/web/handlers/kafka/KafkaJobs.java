package org.daemoxcp.web.handlers.kafka;

import org.daemoxcp.web.i18n.I18n;
import org.json.JSONObject;

/**
 * The jobs of Kafka's long operations: one started with its progress (EventSource), their state, their list, the
 * finished ones cleared.
 *
 * <p>Actions of {@link KafkaApi}, answered from its table (CLASS-SPLIT.md, stage 3).
 */
final class KafkaJobs {

    private KafkaJobs() {}

    /**
     * A new job's id: the work part's start with WorkPart.JOB_PREFIX, so the root part sends their state's questions
     * there (stage 4b); root's never do.
     */
    static String newId(String base) {
        return (org.daemoxcp.web.util.Shell.inWorkPart() ? org.daemoxcp.web.system.WorkPart.JOB_PREFIX : "") + base + "-" + System.currentTimeMillis();
    }

    /**
     * The action "stream_start" {streamAction, params}: an operation with progress handed over, the identifier its
     * EventSource opens it with back. An operation that is not one, or parameters that are not an object, 400 (until
     * 06/12/2026 200, and parameters of another kind were taken for none); too many waiting 503. The parameters are
     * checked by the operation itself, on the stream.
     */
    static JSONObject actionStreamStart(KafkaCall call) {
        JSONObject request = call.request();
        JSONObject response = call.response();
        if (!(request.opt("streamAction") instanceof String streamAction) || !KafkaEventStream.ACTIONS.contains(streamAction))
            return KafkaApi.refuse(response, 400, I18n.tr("server.common.unknownRequest"));
        Object given = request.opt("params");
        if (given != null && !(given instanceof JSONObject)) return KafkaApi.refuse(response, 400, I18n.tr("server.kafka.stream.badParams"));
        JSONObject params = given == null ? new JSONObject() : (JSONObject) given;
        String job = KafkaEventStream.offer(call.sessionId(), params.put("action", streamAction));
        if (job == null) return KafkaApi.refuse(response, 503, I18n.tr("server.kafka.stream.tooMany"));
        return response.put("success", true).put("job", job);
    }

    /**
     * The action "kafka_job_status" {jobId}: the state of a job of Kafka's long operations. An id that is not one 400, a
     * job not known (the panel restarted since it began) 404, so that the page stops asking (until 06/12/2026 both
     * answered 200 with success false, and the page asked again every two seconds for ever).
     */
    static JSONObject actionKafkaJobStatus(KafkaCall call) {
        JSONObject response = call.response();
        if (!(call.request().opt("jobId") instanceof String id) || id.isEmpty())
            return KafkaApi.refuse(response, 400, I18n.tr("server.kafka.job.idRequired"));
        KafkaJob job = KafkaJobRegistry.kafkaJobs.get(id);
        if (job == null) return KafkaApi.refuse(response, 404, I18n.tr("server.kafka.job.notFound"));
        return response.put("success", true).put("job", job.toJson());
    }
}
