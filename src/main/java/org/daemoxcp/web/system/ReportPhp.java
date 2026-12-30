package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * PHP in the periodic report. The sites run in the jails of their PHP version, each a FreeBSD with packages of its own that
 * the server's pkg does not see: until 28/12/2026 the report looked only at the server, so it was silent on the PHP the
 * sites use, and asked to restart the server's php_fpm, which is off on purpose once every site is in a jail.
 */
final class ReportPhp {

    private ReportPhp() {}

    /** What the web server runs on, then what protects it. The server's own PHP is needed only by the sites still on it. Pure. */
    static List<ReportServices.Service> services(boolean sitesOnServersPhp) {
        List<ReportServices.Service> all = new ArrayList<>(List.of(
                // Without nginx or MySQL no site answers: stopped is always news.
                new ReportServices.Service("mail.report.service.nginx", ReportServices.Off.NEWS, "nginx"),
                new ReportServices.Service("mail.report.service.php", sitesOnServersPhp ? ReportServices.Off.NEWS : ReportServices.Off.SAID, "php_fpm", "php-fpm"),
                new ReportServices.Service("mail.report.service.database", ReportServices.Off.NEWS, "mysql-server"),
                new ReportServices.Service("mail.report.service.kafka", ReportServices.Off.SAID, "kafka"),
                new ReportServices.Service("mail.report.service.connect", ReportServices.Off.SAID, "kafka_connect")));
        all.addAll(ReportServices.GUARDS);
        return all;
    }

    /** A site runs on the server's own PHP, or it is not known. */
    static boolean sitesOnServersPhp() {
        List<String> sites = SitesToJails.onHost();
        return sites == null || !sites.isEmpty();
    }

    /**
     * What the report says of the jails, one object each, and of the server's own PHP when nothing uses it any more.
     * network: their catalogs and lists asked again first (the automatic send, which nobody waits for).
     */
    static JSONObject collect(JSONArray toDo, boolean network) {
        JSONArray jails = new JSONArray();
        for (String version : JailUpdates.jails()) {
            Map<String, Object> state = JailUpdates.status(version, network);
            int sites = PhpJails.pools(version).size();
            JSONObject jail = new JSONObject(state).put("sites", sites);
            jails.put(jail);
            JSONObject todo = toDo(version, state, sites);
            if (todo != null) toDo.put(todo);
        }
        JSONObject r = new JSONObject().put("jails", jails);
        if (Boolean.TRUE.equals(HostPhp.state().get("removable"))) {
            r.put("serversPhpUnused", true);
            toDo.put(new JSONObject().put("urgency", 3).put("title", I18n.tr("mail.report.title.phpUnused"))
                    .put("what", I18n.tr("server.report.todo.phpUnused")).put("where", I18n.tr("server.report.where.php")));
        }
        return r;
    }

    /** The one thing to do on a jail, or null. Pure but for the texts. */
    static JSONObject toDo(String version, Map<String, Object> state, int sites) {
        Map<String, String> v = Map.of("v", version);
        if (!Boolean.TRUE.equals(state.get("running"))) {
            if (sites == 0) return null; // no site waits for it
            return new JSONObject().put("urgency", 0).put("title", I18n.tr("mail.report.title.phpStopped", v))
                    .put("what", I18n.trn("server.report.todo.phpStopped", sites, v)).put("where", I18n.tr("server.report.where.phpStopped"));
        }
        List<?> packages = state.get("packages") instanceof List<?> l ? l : null, vulnerable = state.get("vulnerable") instanceof List<?> l ? l : null;
        boolean behind = Boolean.TRUE.equals(state.get("behind")), waiting = packages != null && !packages.isEmpty();
        boolean oldList = vulnerable != null && state.get("vulnerableListWhy") != null;
        List<String> what = new ArrayList<>();
        // Vulnerable with no update waiting: nothing to do here, the report's own part names them.
        boolean named = vulnerable != null && !vulnerable.isEmpty() && (waiting || packages == null);
        if (named) {
            Map<String, String> names = Map.of("names", String.join(", ", vulnerable.stream().map(String::valueOf).toList()));
            what.add(waiting ? I18n.trn("server.report.todo.phpVulnerable", vulnerable.size(), names) : I18n.trn("server.report.todo.phpVulnerableSeen", vulnerable.size(), names));
        }
        if (behind) what.add(I18n.tr("server.report.todo.phpBehind", Map.of("jail", String.valueOf(state.get("freebsd")), "server", String.valueOf(state.get("hostFreebsd")))));
        boolean security = behind || named && waiting;
        if (waiting) what.add(I18n.trn("server.report.todo.phpPackages", packages.size(), Map.of()));
        if (oldList) what.add(I18n.tr("server.report.todo.phpOldList", Map.of("why", String.valueOf(state.get("vulnerableListWhy")))));
        if (packages == null) what.add(I18n.tr("server.report.todo.phpNotRead"));
        else if (vulnerable == null)
            what.add(I18n.tr("server.report.todo.phpNoList", Map.of("why", String.valueOf(state.getOrDefault("vulnerableListWhy", "pkg audit: no answer")))));
        if (what.isEmpty()) return null;
        String notKnown = packages == null ? "mail.report.title.phpNotRead" : vulnerable == null ? "mail.report.title.phpNoList"
                : oldList && !waiting ? "mail.report.title.phpOldList" : null;
        return new JSONObject().put("urgency", security || named ? 1 : notKnown != null ? 3 : 2)
                .put("title", I18n.tr(security ? "mail.report.title.phpSecurity" : notKnown != null ? notKnown : "mail.report.title.phpUpdate", v))
                .put("what", String.join(" ", what)).put("where", I18n.tr("server.report.where.updates"));
    }
}
