package org.daemoxcp.web.handlers.system;

import org.json.JSONObject;

/** An action of {@link SystemApi}: its answer to a call (CLASS-SPLIT.md, stage 3). */
@FunctionalInterface
interface SystemAction {
    JSONObject run(SystemCall call) throws Exception;
}
