package org.daemoxcp.web.handlers.system;

import com.sun.net.httpserver.HttpExchange;
import org.json.JSONObject;

/**
 * What an action of {@link SystemApi} receives from the request it answers (CLASS-SPLIT.md, stage 3): the
 * variables of SystemApi.handle that its case used.
 */
record SystemCall(HttpExchange exchange, String sessionId, JSONObject req) {
}
