package org.daemoxcp.web.handlers.system;

import java.sql.ResultSet;
import org.daemoxcp.web.Main;
import org.json.JSONObject;

/**
 * The software's versions the pages show, kept for thirty seconds.
 *
 * <p>Split out of {@link SystemPackages} (CLASS-SPLIT.md, stage 4).
 */
final class SystemVersions {

    private SystemVersions() {}

    /** The action "versions". */
    // ---------- software versions (SoftwareVersions), kept for thirty seconds ----------
    static JSONObject actionVersions(SystemCall call) throws Exception {
        JSONObject req = call.req();
        JSONObject resp;
        boolean fresh = req.optBoolean("fresh", false);
        resp = org.daemoxcp.web.system.SoftwareVersions.cached(fresh, () -> {
            JSONObject v = org.daemoxcp.web.system.SoftwareVersions.read(org.daemoxcp.web.system.SoftwareVersions.real(
                    SystemVersions::mysqlVersion, SystemVersions::sqliteVersion));
            // The branch next to the versions: which versions arrive depends on it.
            JSONObject branch = org.daemoxcp.web.system.PkgBranch.status(org.daemoxcp.web.system.PkgBranch.real());
            if (branch.optBoolean("success")) v.put("branch", branch.getString("branch"));
            return v;
        });
        return resp;
    }

    /** SELECT VERSION() on a root connection all of its own (the shared one serves the requests), or null. */
    private static String mysqlVersion() {
        String pw = "";
        try (ResultSet rs = Main.dbManager.get_data_config()) {
            if (rs.next()) pw = org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword();
        } catch (Exception ignored) { /* without a password the connection fails and this is said */ }
        try (java.sql.Connection c = Main.dbManager.newMysqlRootConnection(pw);
             java.sql.PreparedStatement st = c.prepareStatement("SELECT VERSION()");
             ResultSet rs = st.executeQuery()) {
            return rs.next() ? rs.getString(1) : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** sqlite_version() on the panel's database: the library the panel really uses. */
    private static String sqliteVersion() {
        try (java.sql.PreparedStatement st = Main.dbManager.get_connection().prepareStatement("SELECT sqlite_version()");
             ResultSet rs = st.executeQuery()) {
            return rs.next() ? rs.getString(1) : null;
        } catch (Exception e) {
            return null;
        }
    }
}
