package org.daemoxcp.web.handlers.kafka;

import org.json.JSONObject;

/**
 * What an action of {@link KafkaApi} receives from the request it answers (CLASS-SPLIT.md, stage 3): the
 * variables of KafkaApi.handlePostRequest that its case used, and the address it came from (for the audit log).
 */
public record KafkaCall(String sessionId, JSONObject request, JSONObject response, String[] turn, String ip) {
}
