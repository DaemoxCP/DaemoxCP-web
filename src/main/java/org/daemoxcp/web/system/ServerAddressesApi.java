package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * The Settings page's "Server addresses" (26/11/2026): the state, the guide's steps towards a goal, a step, and the
 * family the sites and the panel accept. In a class of its own, not in the web server's handlers. Every change wants
 * the settings permission and a recent confirmation (Access.CONFIRMED), and goes to the audit log in the handler.
 *
 * <p>{@code via} is the address of the connection as pf sees it (the TCP peer: behind Cloudflare, Cloudflare's), since
 * the question is which family would shut whoever is using the page out.
 */
public final class ServerAddressesApi {

    /** The administrator has looked at the provider's firewall and it lets IPv6 in (UTC instant), empty if not. */
    static final String V6_FIREWALL = "address_v6_firewall_confirmed";
    /** The goal ("ipv4" or "ipv6") for which the administrator has put the DNS records in order, empty if none. */
    static final String NAMES = "address_names_confirmed";

    private ServerAddressesApi() {}

    /** The state of the addresses and the guide's steps towards the goal. */
    public static JSONObject status(String goalKey, String via) {
        // Without a goal: where the server is now (the family the sites and the panel accept).
        AddressGuide.Goal goal = AddressGuide.Goal.of(goalKey);
        if (goal == null) goal = AddressGuide.Goal.of(IpFamily.effective().key);
        ServerAddresses.State s = ServerAddresses.readForGuide();
        // The two probes together: a family that does not go out waits for its timeout, the other one does not wait for it.
        CompletableFuture<Boolean> out4 = CompletableFuture.supplyAsync(() -> s.v4().present() && ServerAddresses.goesOut("ipv4"));
        CompletableFuture<Boolean> out6 = CompletableFuture.supplyAsync(
                () -> !s.v6().addresses().isEmpty() && s.v6().route() && ServerAddresses.goesOut("ipv6"));
        boolean v4Out = join(out4), v6Out = join(out6);
        IpFamily.Family viaFamily = IpFamily.connectionFamily(via);
        IpFamily.Family chosen = IpFamily.chosen();
        AddressGuide.Facts f = new AddressGuide.Facts(s.v4().present(), v4Out, !s.v4().rcLine().isEmpty(),
                !s.v6().addresses().isEmpty(), v6Out, !setting(V6_FIREWALL).isEmpty(), setting(NAMES),
                chosen == null ? IpFamily.Family.BOTH : chosen, viaFamily, s.sshOnV6());
        List<AddressGuide.Step> plan = AddressGuide.plan(f, goal);

        JSONArray steps = new JSONArray();
        for (AddressGuide.Step st : plan)
            steps.put(new JSONObject().put("id", st.id()).put("who", st.who()).put("status", st.status())
                    .put("blocked", st.blocked() == null ? JSONObject.NULL : I18n.tr(st.blocked())));
        JSONObject state = new JSONObject()
                .put("iface", s.iface() == null ? JSONObject.NULL : s.iface())
                .put("v4", new JSONObject().put("addresses", new JSONArray(s.v4().addresses())).put("route", s.v4().route())
                        .put("internet", v4Out))
                .put("v6", new JSONObject().put("addresses", new JSONArray(s.v6().addresses()))
                        .put("local", new JSONArray(ServerAddresses.addressesAnyScope(s.iface()).stream()
                                .filter(a -> !s.v6().addresses().contains(a)).toList()))
                        .put("route", s.v6().route()).put("internet", v6Out));
        ServerAddresses.Suggestion sg = s.suggestion();
        return new JSONObject().put("success", true).put("goal", goal.key)
                .put("reached", AddressGuide.reached(plan))
                .put("provider", ServerAddresses.provider())
                .put("state", state)
                .put("family", new JSONObject().put("chosen", chosen == null ? JSONObject.NULL : chosen.key)
                        .put("effective", IpFamily.effective().key))
                .put("via", viaFamily == null ? JSONObject.NULL : viaFamily.key).put("sshOnV6", s.sshOnV6())
                .put("firewallConfirmed", !setting(V6_FIREWALL).isEmpty()).put("namesConfirmed", setting(NAMES))
                .put("suggestion", sg == null ? JSONObject.NULL
                        : new JSONObject().put("address", sg.address()).put("prefix", sg.prefix()).put("gateway", sg.gateway())
                                .put("source", sg.source()))
                .put("steps", steps);
    }

    /** One of the guide's steps that the panel does or records. The result says what happened and where its log is. */
    public static JSONObject step(JSONObject req, String via) {
        String action = req.optString("step", "");
        IpFamily.Family viaFamily = IpFamily.connectionFamily(via);
        ServerAddresses.Result r;
        switch (action) {
            case "add-ipv6" -> {
                int prefix = req.optInt("prefix", 64);
                r = ServerAddresses.addIpv6(req.optString("address", "").trim(), prefix, req.optString("gateway", "").trim());
            }
            case "remove-ipv6" -> {
                // The family the administrator is using the page from: from the terminal, not from here.
                if (viaFamily == IpFamily.Family.IPV6) return no("guide.blocked.viaV6");
                r = ServerAddresses.removeIpv6();
                if (r.ok()) save(V6_FIREWALL, "");
            }
            case "add-ipv4" -> r = ServerAddresses.addIpv4();
            case "clean-ipv4" -> r = ServerAddresses.cleanIpv4();
            case "confirm-firewall" -> {
                if (!save(V6_FIREWALL, java.time.Instant.now().toString())) return no("server.addr.notSaved");
                return new JSONObject().put("success", true).put("message", I18n.tr("server.addr.firewallConfirmed"));
            }
            case "confirm-names" -> {
                String goal = req.optString("goal", "");
                if (!goal.equals("ipv4") && !goal.equals("ipv6")) return no("server.addr.badStep");
                if (!save(NAMES, goal)) return no("server.addr.notSaved");
                return new JSONObject().put("success", true).put("message", I18n.tr("server.addr.namesConfirmed"));
            }
            default -> {
                return no("server.addr.badStep");
            }
        }
        return new JSONObject().put("success", r.ok()).put(r.ok() ? "message" : "error", I18n.tr(r.message())).put("journal", r.journal());
    }

    /** The family the sites and the panel accept: done, to confirm (with the warnings), or refused. */
    public static JSONObject family(String key, boolean confirmed, String via) {
        IpFamily.Family f = IpFamily.Family.of(key);
        if (f == null) return no("server.ipf.badChoice");
        IpFamily.Outcome o = IpFamily.choose(f, confirmed, via);
        JSONObject r = new JSONObject().put("success", o.done()).put("confirm", o.confirm())
                .put("warnings", new JSONArray(o.warnings())).put("effective", IpFamily.effective().key);
        if (o.error() != null) r.put("error", o.error());
        return r;
    }

    private static JSONObject no(String key) {
        return new JSONObject().put("success", false).put("error", I18n.tr(key));
    }

    private static boolean join(CompletableFuture<Boolean> f) {
        try {
            return f.get(60, TimeUnit.SECONDS);
        } catch (Exception e) {
            return false;
        }
    }

    static String setting(String key) {
        try {
            String v = org.daemoxcp.web.Main.dbManager == null ? "" : org.daemoxcp.web.Main.dbManager.setting(key, "");
            return v == null ? "" : v;
        } catch (Exception e) {
            return "";
        }
    }

    private static boolean save(String key, String value) {
        return org.daemoxcp.web.Main.dbManager != null && org.daemoxcp.web.Main.dbManager.saveSetting(key, value);
    }
}
