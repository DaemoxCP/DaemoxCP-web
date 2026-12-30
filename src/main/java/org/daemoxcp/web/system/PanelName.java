package org.daemoxcp.web.system;

import org.daemoxcp.web.Main;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.security.AuthStore;
import org.daemoxcp.web.security.PemTls;
import org.daemoxcp.web.security.PfPolicy;
import org.json.JSONObject;

import java.util.List;
import java.util.Locale;

/**
 * The panel's own name, and the one its administrators open it with, when they are not the same.
 *
 * <p>A server whose name changed in the DNS keeps opening by the new one, because the passkeys were made for it (HostCheck);
 * but the configuration keeps the old name, and the emails go out with it. Until 28/12/2026 nothing said so: the owner found
 * out from the weekly report, which still came from the server's old name.
 */
public final class PanelName {

    private PanelName() {}

    /**
     * The name the administrators open the panel with, when none of their passkeys is for the configured one; "" when there
     * is nothing to say. Pure.
     */
    static String usedInstead(String configured, List<String> passkeyNames) {
        String mine = configured == null ? "" : configured.strip().toLowerCase(Locale.ROOT);
        if (!PemTls.dnsName(mine) || passkeyNames.isEmpty() || passkeyNames.contains(mine)) return "";
        List<String> names = passkeyNames.stream().filter(PemTls::dnsName).distinct().toList();
        return names.size() == 1 ? names.getFirst() : "";
    }

    /** For the report: as above, for this panel. */
    static String usedInstead() {
        return usedInstead(PfPolicy.panelName(), AuthStore.passkeyNames());
    }

    /**
     * What the pages show. host: the name this request came with. "other": it is not the panel's, and it can become it
     * (a passkey was made for it: only a signed-in administrator makes one). "oldStays": the name of now has passkeys too,
     * so it goes on opening the panel after the change.
     */
    public static JSONObject status(String host) {
        List<String> names = AuthStore.passkeyNames();
        String mine = PfPolicy.panelName(), here = host == null ? "" : host.toLowerCase(Locale.ROOT);
        JSONObject r = new JSONObject().put("success", true).put("name", mine);
        if (canBecome(mine, here, names)) r.put("other", here).put("oldStays", names.contains(mine.toLowerCase(Locale.ROOT)));
        return r;
    }

    /** A name the panel may take from a request: a real name, not the one it has, and one of the passkeys'. Pure. */
    static boolean canBecome(String mine, String here, List<String> passkeyNames) {
        return PemTls.dnsName(here) && !here.equalsIgnoreCase(mine == null ? "" : mine.strip()) && passkeyNames.contains(here);
    }

    /** The name of this request becomes the panel's: at once, without a restart. pf follows it (the panel's port). */
    public static JSONObject change(String host) {
        String here = host == null ? "" : host.toLowerCase(Locale.ROOT);
        if (!canBecome(PfPolicy.panelName(), here, AuthStore.passkeyNames()))
            return new JSONObject().put("success", false).put("error", I18n.tr("server.panelName.notThis"));
        if (!Main.dbManager.setPanelHost(here)) return new JSONObject().put("success", false).put("error", I18n.tr("server.panelName.notSaved"));
        PfPolicy.ensure();
        return status(here).put("changed", true);
    }
}
