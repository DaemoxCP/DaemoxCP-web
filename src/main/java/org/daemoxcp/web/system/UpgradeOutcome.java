package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * After the real upgrade, every change in the inventory that the signed plan does not explain (UPDATES-LIKE-MAIL.md,
 * stage 2; DaemoxCP Mail's UpgradeOutcome). {@link PackagePlan#verifyOutcome} walks through the lines of the PLAN: it
 * sees a package of the plan that did not get where it should, and cannot see a changed package that was not in the
 * plan. In DaemoxCP Mail, on its VM on 2026-10-18, a signed plan of ten changes and no removal ran, pkg found a file
 * conflict, redid its sums and REMOVED a library: the ten lines were all "ok". Here the inventories before and after
 * are compared from the other direction. The two checks are complementary and both are needed.
 */
public final class UpgradeOutcome {

    private UpgradeOutcome() {}

    /** The installed versions without the lock state: {@code name -> version}. */
    public static Map<String, String> versionsOnly(Map<String, String[]> installed) {
        Map<String, String> r = new java.util.TreeMap<>();
        if (installed != null)
            for (Map.Entry<String, String[]> e : installed.entrySet())
                if (e.getValue() != null && e.getValue().length > 0) r.put(e.getKey(), e.getValue()[0]);
        return r;
    }

    /**
     * What REALLY changed compared with the signed plan. Pure: it receives the two inventories and the plan.
     *
     * @return one entry per divergence: {@code name}, {@code happened} ("removed", "installed", "changed"),
     *         {@code from}, {@code to}, {@code why}
     */
    public static JSONArray divergences(Map<String, String> before, Map<String, String> after, JSONObject plan) {
        Map<String, String> a = before == null ? Map.of() : before;
        Map<String, String> b = after == null ? Map.of() : after;
        // The plan's lines by name; a name twice would make the plan ambiguous, and the first is the one shown.
        Map<String, JSONObject> planned = new HashMap<>();
        JSONArray c = plan == null ? null : plan.optJSONArray("changes");
        for (int i = 0; c != null && i < c.length(); i++) {
            JSONObject x = c.getJSONObject(i);
            planned.putIfAbsent(x.optString("name"), x);
        }
        Set<String> names = new java.util.TreeSet<>(a.keySet());
        names.addAll(b.keySet());
        JSONArray outside = new JSONArray();
        for (String name : names) {
            String versionA = a.get(name), versionB = b.get(name);
            String happened = versionA == null ? "installed" : versionB == null ? "removed"
                            : versionA.equals(versionB) ? null : "changed";
            if (happened == null) continue;
            JSONObject p = planned.get(name);
            if (p == null) {
                outside.put(entry(name, happened, versionA, versionB, I18n.tr("server.plan.d.notInPlan")));
                continue;
            }
            // In the plan: the kind and the target version must match.
            String type = p.optString("type"), expected = p.optString("to");
            boolean matches = switch (happened) {
                case "removed" -> "remove".equals(type);
                case "installed" -> "install".equals(type) && expected.equals(versionB);
                default -> ("upgrade".equals(type) || "downgrade".equals(type)) && expected.equals(versionB);
            };
            if (matches) continue;
            outside.put(entry(name, happened, versionA, versionB, I18n.tr("server.plan.d.planSaid", Map.of(
                    "kind", PackagePlan.kindName(type),
                    "expected", expected.isEmpty() ? I18n.tr("server.packagePlan.removed") : expected))));
        }
        return outside;
    }

    private static JSONObject entry(String name, String happened, String from, String to, String why) {
        return new JSONObject().put("name", name).put("happened", happened)
                .put("from", from == null ? "" : from).put("to", to == null ? "" : to).put("why", why);
    }

    /** A divergence in one line, in the reader's language. */
    public static String divergenceInLine(JSONObject d) {
        String name = d.optString("name");
        String text = switch (d.optString("happened")) {
            case "removed" -> I18n.tr("server.plan.d.removed", Map.of("name", name, "version", d.optString("from")));
            case "installed" -> I18n.tr("server.plan.d.installed", Map.of("name", name, "version", d.optString("to")));
            default -> I18n.tr("server.plan.d.changed", Map.of("name", name, "from", d.optString("from"), "to", d.optString("to")));
        };
        return text + " — " + d.optString("why");
    }
}
