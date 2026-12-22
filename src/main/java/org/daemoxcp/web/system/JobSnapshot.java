package org.daemoxcp.web.system;

import org.json.JSONObject;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * How packages and services are at the start of a job that changes the software: the installed packages with their
 * versions, and which of the panel's services run. Written on disk with the job's turn (PackageQueue): if the job
 * dies half way, the running panel compares it with how things are and completes the job (UPDATES-LIKE-MAIL.md,
 * stage 1; DaemoxCP Mail's UpdateManager.jobSnapshot).
 */
public final class JobSnapshot {

    private JobSnapshot() {}

    /** The services whose state is taken: the web server's own. A test may put others in their place. */
    static volatile Supplier<List<String>> services = () -> List.of("nginx", "mysql-server", "php_fpm", "kafka", "kafka_connect");

    /** Which of the services run now, by "service NAME status" (its value passed as "$1", never in the text). */
    public static Map<String, Boolean> servicesState() {
        Map<String, Boolean> m = new LinkedHashMap<>();
        for (String s : services.get()) m.put(s, PackagePlan.run("service \"$1\" status >/dev/null 2>&1", 30, s).succeeded());
        return m;
    }

    /** {"inventory": {name: version}, "services": {name: running}}, read now. */
    public static JSONObject take() {
        JSONObject inv = new JSONObject();
        for (Map.Entry<String, String[]> e : PackagePlan.installed().entrySet()) inv.put(e.getKey(), e.getValue()[0]);
        JSONObject svc = new JSONObject();
        for (Map.Entry<String, Boolean> e : servicesState().entrySet()) svc.put(e.getKey(), e.getValue());
        return new JSONObject().put("inventory", inv).put("services", svc);
    }
}
