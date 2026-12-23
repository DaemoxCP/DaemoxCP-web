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

    /**
     * Which of the services run now, by "service NAME status" (its value passed as "$1", never in the text). One look, a
     * page asks for it too: a MySQL still starting counts as running, and nobody waits for it here.
     */
    public static Map<String, Boolean> servicesState() {
        Map<String, Boolean> m = new LinkedHashMap<>();
        for (String s : services.get()) m.put(s, PackageServices.runsOrStarts(s));
        return m;
    }

    /**
     * The services that ran before and do not run now. One that is starting is given the time it needs
     * (PackageServices.cameUp): for a job's own thread, never for a page.
     */
    public static List<String> fallen(Map<String, Boolean> before) {
        Map<String, Boolean> now = servicesState();
        List<String> out = new java.util.ArrayList<>();
        for (Map.Entry<String, Boolean> e : before.entrySet())
            if (Boolean.TRUE.equals(e.getValue()) && !(Boolean.TRUE.equals(now.get(e.getKey())) && cameUp.test(e.getKey()))) out.add(e.getKey());
        return out;
    }

    /** Is it running, given the time it needs? A variable only for the tests, with their own services. */
    static volatile java.util.function.Predicate<String> cameUp = s -> PackageServices.cameUp(s, 0);

    /** {"inventory": {name: version}, "locked": [name], "services": {name: running}}, read now. */
    public static JSONObject take() {
        JSONObject inv = new JSONObject();
        org.json.JSONArray locked = new org.json.JSONArray();
        for (Map.Entry<String, String[]> e : PackagePlan.installed().entrySet()) {
            inv.put(e.getKey(), e.getValue()[0]);
            if ("1".equals(e.getValue()[1])) locked.put(e.getKey());
        }
        JSONObject svc = new JSONObject();
        for (Map.Entry<String, Boolean> e : servicesState().entrySet()) svc.put(e.getKey(), e.getValue());
        return new JSONObject().put("inventory", inv).put("locked", locked).put("services", svc);
    }
}
