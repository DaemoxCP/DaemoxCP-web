package org.daemoxcp.web.handlers.kafka;

import org.json.JSONObject;

/** An action of {@link KafkaApi}: its answer to a call (CLASS-SPLIT.md, stage 3). */
@FunctionalInterface
public interface KafkaAction {
    JSONObject run(KafkaCall call) throws Exception;
}
