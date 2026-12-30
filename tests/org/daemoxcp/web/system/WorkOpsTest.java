package org.daemoxcp.web.system;

import org.daemoxcp.web.webserver.RootChannel;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The root operations of the work part and their request token (WorkOps; ROOT-REDUCTION.md stage 2, 29/11/2026).
 *
 * <ol>
 *   <li>The token's rules: no token, a token not of this shape, a token of no request, an operation no route uses,
 *       an operation of another route, a changing operation with a request that may only read: refused. A live token of
 *       the route: served.</li>
 *   <li>After the request: an operation a job may use, for 30 minutes and not after; any other, never.</li>
 *   <li>The operations' own checks: an audit line of another shape, MySQL's own schemas for the copy.</li>
 *   <li>Over a real socket, as the work part asks: an answer, a refusal as an IOException with its reason, the token of
 *       the thread (and of a job's thread, withToken); a socket that serves only another user's peer serves nothing.</li>
 * </ol>
 *
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.WorkOpsTest
 */
public class WorkOpsTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    public static void main(String[] args) throws Exception {
        AtomicReference<String> ran = new AtomicReference<>();
        // Test operations beside the real ones: what they ran, nothing else.
        WorkOps.define(new WorkOps.Op("test_read", Set.of("/route_a"), false, false, (ctx, a) -> {
            ran.set("read by " + ctx.admin);
            return new JSONObject().put("ok", true).put("admin", ctx.admin);
        }));
        WorkOps.define(new WorkOps.Op("test_change", Set.of("/route_a"), true, false, (ctx, a) -> {
            ran.set("changed");
            return new JSONObject().put("ok", true);
        }));
        WorkOps.define(new WorkOps.Op("test_lang", Set.of("/route_a"), false, false, (ctx, a) ->
                new JSONObject().put("lang", org.daemoxcp.web.i18n.I18n.current())));
        WorkOps.define(new WorkOps.Op("test_bound", Set.of("/route_a"), true, false, (ctx, a) -> {
            ran.set("bound");
            return new JSONObject().put("ok", true);
        }, Set.of("go")));
        WorkOps.define(new WorkOps.Op("test_once", Set.of("/route_a"), true, false, (ctx, a) -> {
            ctx.once("test_once");
            ran.set("once");
            return new JSONObject().put("ok", true);
        }));
        WorkOps.define(new WorkOps.Op("test_job", Set.of("/route_a"), true, true, (ctx, a) -> {
            ran.set("job");
            return new JSONObject().put("ok", true);
        }));

        System.out.println("== 1. The token's rules ==");
        String reading = WorkOps.open("/route_a", false, "viewer", "s1", "203.0.113.5", "panel.example.net");
        String changing = WorkOps.open("/route_a", true, "owner", "s2", "203.0.113.6", "panel.example.net");
        String other = WorkOps.open("/route_b", true, "owner", "s3", "203.0.113.7", "panel.example.net");
        check("no token: refused", WorkOps.refusal(null, "test_read") != null);
        check("a token not of the shape: refused", WorkOps.refusal("abc", "test_read") != null);
        check("a token of no request: refused", WorkOps.refusal("cd".repeat(32), "test_read") != null);
        check("an operation that does not exist: refused", WorkOps.refusal(changing, "no_such_op") != null);
        check("an operation of another route: refused (" + WorkOps.refusal(other, "test_read") + ")", WorkOps.refusal(other, "test_read") != null);
        check("a changing operation with a request that may only read: refused (" + WorkOps.refusal(reading, "test_change") + ")",
                WorkOps.refusal(reading, "test_change") != null);
        check("a reading operation with a reading request: served", WorkOps.refusal(reading, "test_read") == null);
        check("a changing operation with a changing request: served", WorkOps.refusal(changing, "test_change") == null);
        // An operation bound to actions: only for a request of one of them, as root read and checked it (Access).
        String go = WorkOps.open("/route_a", true, "owner", "s2a", "203.0.113.6", "panel.example.net", "", "go");
        String stop = WorkOps.open("/route_a", true, "owner", "s2b", "203.0.113.6", "panel.example.net", "", "stop");
        String readingGo = WorkOps.open("/route_a", false, "viewer", "s2c", "203.0.113.6", "panel.example.net", "", "go");
        check("an operation bound to an action: served for its action (" + WorkOps.refusal(go, "test_bound") + ")", WorkOps.refusal(go, "test_bound") == null);
        check("  refused for another action, for a request without one, for its action that may only read ("
                        + WorkOps.refusal(stop, "test_bound") + "; " + WorkOps.refusal(changing, "test_bound") + ")",
                WorkOps.refusal(stop, "test_bound") != null && WorkOps.refusal(changing, "test_bound") != null
                        && WorkOps.refusal(readingGo, "test_bound") != null);
        check("  an operation bound to none: served whatever the action", WorkOps.refusal(stop, "test_change") == null && WorkOps.refusal(go, "test_read") == null);
        ran.set(null);
        JSONObject boundRefused = WorkOps.run(stop, "test_bound", null);
        check("  run for another action: refused, nothing done", boundRefused.has("refused") && ran.get() == null);
        WorkOps.close(go);
        WorkOps.close(stop);
        WorkOps.close(readingGo);
        // An operation asked once per request (Context.once): the second call of the same request refused, before it runs.
        String onceA = WorkOps.open("/route_a", true, "owner", "s2d", "203.0.113.6", "panel.example.net"),
                onceB = WorkOps.open("/route_a", true, "owner", "s2e", "203.0.113.6", "panel.example.net");
        JSONObject firstOnce = WorkOps.run(onceA, "test_once", null);
        ran.set(null);
        JSONObject secondOnce = WorkOps.run(onceA, "test_once", null);
        boolean secondRan = ran.get() != null;
        JSONObject otherOnce = WorkOps.run(onceB, "test_once", null);
        check("an operation once per request: served, the second call of the request refused (" + secondOnce + "), another request served",
                firstOnce.optBoolean("ok") && secondOnce.optString("refused").contains("already ran") && !secondRan && otherOnce.optBoolean("ok"));
        WorkOps.close(onceA);
        WorkOps.close(onceB);
        JSONObject r = WorkOps.run(reading, "test_read", null);
        check("it runs with the request's administrator, decided by root (" + ran.get() + ")", r.optBoolean("ok") && "read by viewer".equals(ran.get()));
        // Over the root operations' socket: only a route /op/<name> is an operation, whatever comes after another prefix.
        ran.set(null);
        byte[] asked = new JSONObject().put("token", reading).put("args", new JSONObject()).toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        JSONObject overSocket = WorkOps.answer("/op/test_read", asked);
        check("over the socket: /op/test_read answered", overSocket.optBoolean("ok") && "read by viewer".equals(ran.get()));
        // Root answers over the socket in English (RootChannel): an operation speaks the language of the request it serves.
        String inEnglish = org.daemoxcp.web.i18n.I18n.inLanguage("en", () -> WorkOps.open("/route_a", false, "viewer", "s4", "203.0.113.5", "panel.example.net"));
        String inItalian = org.daemoxcp.web.i18n.I18n.inLanguage("it", () -> WorkOps.open("/route_a", false, "viewer", "s5", "203.0.113.5", "panel.example.net"));
        java.util.function.Function<String, byte[]> question = t -> new JSONObject().put("token", t).put("args", new JSONObject()).toString()
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String[] rootsAfter = new String[1];
        String english = org.daemoxcp.web.i18n.I18n.inLanguage("it", () -> WorkOps.answer("/op/test_lang", question.apply(inEnglish)).optString("lang"));
        String italian = org.daemoxcp.web.i18n.I18n.inLanguage("en", () -> {
            String l = WorkOps.answer("/op/test_lang", question.apply(inItalian)).optString("lang");
            rootsAfter[0] = org.daemoxcp.web.i18n.I18n.current();
            return l;
        });
        check("an operation in its request's language, whatever root's thread speaks (" + english + ", " + italian + "); root's own after (" + rootsAfter[0] + ")",
                "en".equals(english) && "it".equals(italian) && "en".equals(rootsAfter[0]));
        WorkOps.close(inEnglish);
        WorkOps.close(inItalian);
        ran.set(null);
        boolean onlyOps = true;
        for (String route : new String[] { "/xx/test_read", "/api/test_read", "op/test_read", "/op", "/" }) {
            JSONObject a;
            try {
                a = WorkOps.answer(route, asked);
            } catch (RuntimeException e) {
                a = new JSONObject();
            }
            onlyOps &= a.has("refused");
        }
        check("  another route, one of the same length, a short one: refused, nothing run", onlyOps && ran.get() == null);
        check("the real operations name their routes: audit only for the pages that write a line of theirs, the import's file only for its start",
                WorkOps.OPS.get("audit").routes().equals(Set.of("/mysql_user_remote", "/mysql_user_site", "/insert_mysql_user_db", "/change_mysql_user", "/mysql_user_password",
                        "/update_mysql_description", "/api/truncate_database", "/delete_mysql_user", "/api/sql/export/start",
                        "/api/sql/export/delete", "/api/sql/export/download", "/api/sql/import/start", "/api/sql/import/cancel",
                        "/mysql_config_api", "/kafka_api", "/kafka_sse", "/cloudflare_api"))
                && WorkOps.OPS.get("take_import_file").routes().equals(Set.of("/api/sql/import/start"))
                && WorkOps.OPS.get("take_import_file").changing() && !WorkOps.OPS.containsKey("dump_before_deletion")
                && WorkOps.OPS.get("passkey_verify").changing() && !WorkOps.OPS.get("passkey_needed").changing());
        check("  each route its own lines and no other's; only the download's line from a reading", WorkOps.AUDIT_LINES.equals(java.util.Map.ofEntries(
                java.util.Map.entry("/mysql_user_remote", Set.of("MYSQL_USER_OPEN", "MYSQL_USER_LOCAL")),
                java.util.Map.entry("/mysql_user_site", Set.of("MYSQL_USER_SITE")),
                java.util.Map.entry("/insert_mysql_user_db", Set.of("MYSQL_DB_CREATED")),
                java.util.Map.entry("/change_mysql_user", Set.of("MYSQL_PASSWORD_CHANGED")),
                java.util.Map.entry("/mysql_user_password", Set.of("MYSQL_PASSWORD_REVEALED")),
                java.util.Map.entry("/update_mysql_description", Set.of("MYSQL_DESCRIPTION_CHANGED")),
                java.util.Map.entry("/api/truncate_database", Set.of("MYSQL_DB_EMPTIED")),
                java.util.Map.entry("/delete_mysql_user", Set.of("MYSQL_DB_DELETION_STARTED")),
                java.util.Map.entry("/api/sql/export/start", Set.of("SQL_EXPORT_STARTED")),
                java.util.Map.entry("/api/sql/export/delete", Set.of("SQL_EXPORT_DELETED")),
                java.util.Map.entry("/api/sql/export/download", Set.of("SQL_EXPORT_DOWNLOADED")),
                java.util.Map.entry("/api/sql/import/start", Set.of("SQL_IMPORT_STARTED")),
                java.util.Map.entry("/api/sql/import/cancel", Set.of("SQL_IMPORT_CANCELLED")),
                java.util.Map.entry("/mysql_config_api", Set.of("MYSQL_PROCESSES_KILLED")),
                java.util.Map.entry("/kafka_api", Set.of("KAFKA_TOPIC_CREATED", "KAFKA_TOPIC_DELETED", "KAFKA_CONNECTOR_RESUMED", "KAFKA_CONNECTOR_RESTARTED", "KAFKA_CONNECTOR_COPIED_AGAIN", "KAFKA_CONNECTOR_DELETED", "KAFKA_CONNECTOR_DELETION_STARTED",
                        "KAFKA_FAILED_CLEANUP_STARTED", "KAFKA_CONNECTOR_DESCRIPTION_CHANGED",
                        "KAFKA_PRESET_SAVED", "KAFKA_PRESET_CHANGED", "KAFKA_PRESET_DELETED", "KAFKA_PRESETS_IMPORTED")),
                java.util.Map.entry("/kafka_sse", Set.of("KAFKA_CONNECTOR_CREATED")),
                java.util.Map.entry("/cloudflare_api", Set.of("CLOUDFLARE_ACCOUNT_ADDED", "CLOUDFLARE_ACCOUNT_CHANGED", "CLOUDFLARE_ACCOUNT_DELETED"))))
                && WorkOps.AUDIT_READ_LINES.equals(Set.of("SQL_EXPORT_DOWNLOADED")));
        // SITES-OUT-OF-ROOT.md stage 6c: SiteApisTest runs them with the sites' pages.
        WorkOps.Op settings = WorkOps.OPS.get("site_state"), preload = WorkOps.OPS.get("sites_preload"), change = WorkOps.OPS.get("site_setting");
        check("the sites' operations: a setting read by the three pages that show one, the preload by the HTTPS page, the change by the four,"
                + " none after its request", settings.routes().equals(Set.of("/api/vhost_caching", "/api/vhost_https", "/vhost_php_api"))
                && !settings.changing() && preload.routes().equals(Set.of("/api/vhost_https")) && !preload.changing()
                && change.routes().equals(Set.of("/api/vhost_caching", "/api/vhost_https", "/vhost_php_api", "/api/vhost_regenerate"))
                && change.changing() && !settings.afterRequest() && !preload.afterRequest() && !change.afterRequest());
        WorkOps.Op list = WorkOps.OPS.get("sites_list"), parent = WorkOps.OPS.get("site_parent"), syncs = WorkOps.OPS.get("sites_sync"),
                sync = WorkOps.OPS.get("site_sync"), key = WorkOps.OPS.get("site_key"), perms = WorkOps.OPS.get("site_permissions");
        check("  the Sites list, the parent's certificate, the Cloudflare switches and the key read, each by its own page only; a switch"
                + " set and the permissions given back by theirs, which change; none after its request",
                list.routes().equals(Set.of("/get_vhosts")) && !list.changing() && parent.routes().equals(Set.of("/vhost_parent_certs")) && !parent.changing()
                        && syncs.routes().equals(Set.of("/vhost_cf_sync")) && !syncs.changing() && sync.routes().equals(Set.of("/vhost_cf_sync")) && sync.changing()
                        && key.routes().equals(Set.of("/api/vhost_key")) && !key.changing()
                        && perms.routes().equals(Set.of("/api/fix_permissions")) && perms.changing()
                        && java.util.stream.Stream.of(list, parent, syncs, sync, key, perms).noneMatch(WorkOps.Op::afterRequest));
        WorkOps.Op nginx = WorkOps.OPS.get("nginx_state"), repair = WorkOps.OPS.get("nginx_repair"), keys = WorkOps.OPS.get("sites_keys"),
                scan = WorkOps.OPS.get("sites_check"), fix = WorkOps.OPS.get("sites_fix"), diagnosis = WorkOps.OPS.get("ssl_diagnostics");
        check("  nginx's health read and repaired, the keys secured, the sites checked and fixed, the SSL diagnosis: each by its own page"
                + " only, the repairs changing; none after its request",
                nginx.routes().equals(Set.of("/api/nginx_health")) && !nginx.changing() && repair.routes().equals(Set.of("/api/nginx_health")) && repair.changing()
                        && keys.routes().equals(Set.of("/api/fix_all_ssl_permissions")) && keys.changing()
                        && scan.routes().equals(Set.of("/api/vhost_checker")) && !scan.changing() && fix.routes().equals(Set.of("/api/vhost_checker")) && fix.changing()
                        && diagnosis.routes().equals(Set.of("/api/ssl_diagnostics")) && !diagnosis.changing()
                        && java.util.stream.Stream.of(nginx, repair, keys, scan, fix, diagnosis).noneMatch(WorkOps.Op::afterRequest));
        WorkOps.Op users = WorkOps.OPS.get("sites_users"), phpState = WorkOps.OPS.get("site_php_state"), isolate = WorkOps.OPS.get("site_isolate"),
                isolateAll = WorkOps.OPS.get("sites_isolate"), php = WorkOps.OPS.get("site_php"), phpStatus = WorkOps.OPS.get("site_php_status");
        check("  the sites' users and PHP: read, a PHP job's state read, a site or every site isolated and a PHP moved, which change; each by"
                + " the users' page only, none after its request (the PHP job runs in root)",
                java.util.stream.Stream.of(users, phpState, isolate, isolateAll, php, phpStatus).allMatch(o -> o.routes().equals(Set.of("/api/vhost_users"))
                        && !o.afterRequest())
                        && !users.changing() && !phpState.changing() && !phpStatus.changing() && isolate.changing() && isolateAll.changing() && php.changing());
        WorkOps.Op certJob = WorkOps.OPS.get("site_cert_job"), certs = WorkOps.OPS.get("sites_certs"), certState = WorkOps.OPS.get("site_cert_state"),
                issue = WorkOps.OPS.get("site_cert_issue"), stopRenewals = WorkOps.OPS.get("site_cert_stop"), install = WorkOps.OPS.get("acme_install");
        check("  a site's certificate: its card, every site's, a job read for any of the page's requests; an order, a stop, acme.sh's package"
                        + " changing, each only for its own action (the package needs more than an order); none after its request (the jobs run in root)",
                java.util.stream.Stream.of(certJob, certs, certState, issue, stopRenewals, install).allMatch(o -> o.routes().equals(Set.of("/api/vhost_certificate"))
                        && !o.afterRequest())
                        && java.util.stream.Stream.of(certJob, certs, certState).allMatch(o -> !o.changing() && o.actions() == null)
                        && issue.changing() && Set.of("issue").equals(issue.actions()) && stopRenewals.changing() && Set.of("stop").equals(stopRenewals.actions())
                        && install.changing() && Set.of("install_acme").equals(install.actions()));
        WorkOps.Op make = WorkOps.OPS.get("site_make"), makeJob = WorkOps.OPS.get("site_make_job"), form = WorkOps.OPS.get("site_form"),
                update = WorkOps.OPS.get("site_update"), preview = WorkOps.OPS.get("site_delete_preview"), delete = WorkOps.OPS.get("site_delete");
        check("  a site made, changed, deleted: each by its own page only, the making's job and the form read, the deletion's preview read;"
                        + " none after its request (the making's job runs in root), none bound to an action",
                make.routes().equals(Set.of("/insert_vhost")) && make.changing() && makeJob.routes().equals(Set.of("/insert_vhost")) && !makeJob.changing()
                        && form.routes().equals(Set.of("/insert_vhost")) && !form.changing()
                        && update.routes().equals(Set.of("/modify_virtualhost")) && update.changing()
                        && preview.routes().equals(Set.of("/delete_vhost")) && !preview.changing() && delete.routes().equals(Set.of("/delete_vhost")) && delete.changing()
                        && java.util.stream.Stream.of(make, makeJob, form, update, preview, delete).allMatch(o -> !o.afterRequest() && o.actions() == null));
        // SITES-OUT-OF-ROOT.md stage 6d: the file manager's page in the work part.
        WorkOps.Op filesRead = WorkOps.OPS.get("site_files_read"), filesChange = WorkOps.OPS.get("site_files_change");
        check("  a site's files: listed and read for any of the file manager's requests; a change only for the action root read, one of"
                        + " the page's changes; none after its request",
                filesRead.routes().equals(Set.of("/files_api")) && !filesRead.changing() && filesRead.actions() == null
                        && filesChange.routes().equals(Set.of("/files_api")) && filesChange.changing()
                        && filesChange.actions().equals(Set.of("save", "mkdir", "newfile", "rename", "delete", "chmod", "move", "copy",
                                "extract", "upload", "upload_stop"))
                        && !filesRead.afterRequest() && !filesChange.afterRequest());
        // Every operation of the sites that changes something runs once per request: its own name given to Context.once,
        // first thing (a work part taken over, with one request in flight, changes one thing, never every site).
        String siteOps = java.nio.file.Files.readString(java.nio.file.Path.of("src/main/java/org/daemoxcp/web/system/SiteOps.java"));
        java.util.List<String> changingOps = new java.util.ArrayList<>(), notOnce = new java.util.ArrayList<>();
        java.util.regex.Matcher def = java.util.regex.Pattern.compile("new WorkOps\\.Op\\(\"([a-z_]+)\", Set\\.of\\([A-Z, ]+\\), true, false, \\(ctx, a\\) -> \\{\\n\\s*ctx\\.once\\(\"([a-z_]+)\"\\);|new WorkOps\\.Op\\(\"([a-z_]+)\", Set\\.of\\([A-Z, ]+\\), true")
                .matcher(siteOps);
        while (def.find()) {
            String name = def.group(1) != null ? def.group(1) : def.group(3);
            changingOps.add(name);
            if (def.group(1) == null || !def.group(1).equals(def.group(2))) notOnce.add(name);
        }
        long changingDefined = WorkOps.OPS.values().stream().filter(o -> o.changing() && o.routes().stream().allMatch(route -> route.contains("vhost")
                || route.equals("/modify_virtualhost") || route.equals("/api/fix_permissions") || route.equals("/api/nginx_health")
                || route.equals("/api/fix_all_ssl_permissions") || route.equals("/files_api"))).count();
        check("  every changing operation of the sites once per request, first thing (" + changingOps.size() + " of " + changingDefined + "; not: "
                + notOnce + ")", notOnce.isEmpty() && changingOps.size() == 16 && changingDefined == 16);

        System.out.println("\n== 1b. The sites' FTP users ==");
        java.util.Map<String, String> ftp = java.util.Map.of("ftp_on", "turn_on", "ftp_off", "turn_off", "ftp_users_again", "start_again", "ftp_user_add", "add_user",
                "ftp_user_change", "change_user", "ftp_user_password", "new_password", "ftp_user_remove", "remove_user");
        check("its page's requests only: the state and a job read, each change only for its own action, none after its request",
                java.util.stream.Stream.of("ftp_state", "ftp_job").map(WorkOps.OPS::get).allMatch(o -> !o.changing() && o.actions() == null)
                        && ftp.entrySet().stream().allMatch(e -> WorkOps.OPS.get(e.getKey()).changing() && Set.of(e.getValue()).equals(WorkOps.OPS.get(e.getKey()).actions()))
                        && WorkOps.OPS.values().stream().filter(o -> o.name().startsWith("ftp_")).allMatch(o -> o.routes().equals(Set.of("/api/ftp")) && !o.afterRequest())
                        && WorkOps.OPS.keySet().stream().filter(n -> n.startsWith("ftp_")).count() == ftp.size() + 2);
        JSONObject nowhere = new JSONObject().put("domain", "no-such-site.example.net").put("name", "shop").put("on", true);
        for (String op : java.util.List.of("ftp_user_add", "ftp_user_change", "ftp_user_password", "ftp_user_remove")) {
            String ftpAsked = WorkOps.open("/api/ftp", true, "owner", "ftp-" + op, "203.0.113.6", "panel.example.net", "", ftp.get(op));
            JSONObject none = WorkOps.run(ftpAsked, op, nowhere);
            check("  " + op + ": a site there is not, said; asked again by the same request, refused", !none.has("refused") && !none.optBoolean("exists", true) && !none.has("result")
                    && WorkOps.run(ftpAsked, op, nowhere).has("refused"));
            WorkOps.close(ftpAsked);
        }
        String turnOn = WorkOps.open("/api/ftp", true, "owner", "ftp-on", "203.0.113.6", "panel.example.net", "", "turn_on");
        JSONObject noKind = WorkOps.run(turnOn, "ftp_on", new JSONObject().put("kind", "none"));
        check("  ftp_on: a certificate that is neither of the two refused, no job; once per request (" + noKind + ")", noKind.has("result")
                && !noKind.getJSONObject("result").optBoolean("success") && !noKind.getJSONObject("result").has("jobId")
                && WorkOps.run(turnOn, "ftp_on", new JSONObject().put("kind", "none")).has("refused"));
        check("  and never turns it off", WorkOps.run(turnOn, "ftp_off", null).has("refused"));
        WorkOps.close(turnOn);
        String ftpOps = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/SiteFtp.java"));
        check("  ftp_off and ftp_users_again too, first thing", java.util.List.of("ftp_off", "ftp_users_again").stream()
                .allMatch(n -> ftpOps.replaceAll("\\s+", " ").contains("\"" + n + "\", route, true, false, (ctx, a) -> { ctx.once(\"" + n + "\");")));

        System.out.println("\n== 2. After the request ==");
        WorkOps.close(changing);
        check("closed: an operation a job may use is still served", WorkOps.refusal(changing, "test_job") == null);
        check("  any other is refused", WorkOps.refusal(changing, "test_change") != null && WorkOps.refusal(changing, "test_read") != null);
        WorkOps.TOKENS.get(changing).closedAt = System.currentTimeMillis() - WorkOps.AFTER_REQUEST_MS - 1000;
        check("  after 30 minutes the job's operations too", WorkOps.refusal(changing, "test_job") != null);
        String fresh = WorkOps.open("/route_a", true, "owner", "s4", "203.0.113.8", "panel.example.net");
        check("  and the old token is gone at the next open", !WorkOps.TOKENS.containsKey(changing) && WorkOps.TOKENS.containsKey(fresh));

        System.out.println("\n== 3. The operations' own checks ==");
        String remote = WorkOps.open("/mysql_user_remote", true, "owner", "s5", "203.0.113.9", "panel.example.net");
        check("an audit line of another shape: refused, nothing written (" + WorkOps.run(remote, "audit",
                new JSONObject().put("action", "x; DROP").put("detail", "")) + ")",
                WorkOps.run(remote, "audit", new JSONObject().put("action", "x; DROP").put("detail", "")).has("refused"));
        // PAGES-SHAPE.md: each page writes only its own lines, and a request that may only read only a reading's line;
        // root writes them with the request's administrator and address, whatever the work part says.
        org.daemoxcp.web.db.DatabaseManager auditBefore = org.daemoxcp.web.Main.dbManager;
        Path auditDir = Files.createTempDirectory("work-ops-audit");
        org.daemoxcp.web.Main.dbManager = new org.daemoxcp.web.db.DatabaseManager("jdbc:sqlite:" + auditDir.resolve("audit.db"));
        try {
            try (java.sql.Statement st = org.daemoxcp.web.Main.dbManager.get_connection().createStatement()) {
                st.executeUpdate("CREATE TABLE audit_log (id INTEGER PRIMARY KEY AUTOINCREMENT, created_at DATETIME NOT NULL,"
                        + " actor TEXT NOT NULL, action TEXT NOT NULL, detail TEXT NOT NULL DEFAULT '', ip TEXT NOT NULL DEFAULT '')");
            }
            String exportStart = WorkOps.open("/api/sql/export/start", true, "owner", "s5b", "203.0.113.10", "panel.example.net");
            String readingStart = WorkOps.open("/api/sql/export/start", false, "owner", "s5c", "203.0.113.10", "panel.example.net");
            String download = WorkOps.open("/api/sql/export/download", false, "owner", "s5d", "203.0.113.11", "panel.example.net");
            // The work part naming another administrator or address: root writes the request's own (the rows below).
            java.util.function.Function<String, JSONObject> line = action -> new JSONObject().put("action", action).put("detail", "database=shopdb")
                    .put("admin", "mallory").put("actor", "mallory").put("ip", "198.51.100.66").put("clientIp", "198.51.100.66");
            check("the SQL pages' lines: the export's start writes its own (" + WorkOps.run(exportStart, "audit", line.apply("SQL_EXPORT_STARTED")) + ")",
                    WorkOps.run(exportStart, "audit", line.apply("SQL_EXPORT_STARTED")).optBoolean("written"));
            try (java.sql.Statement st = org.daemoxcp.web.Main.dbManager.get_connection().createStatement()) {
                st.executeUpdate("ALTER TABLE audit_log RENAME TO away");
                check("  a line that could not be written is not said to be: what waits for it (a password shown) does not happen",
                        !WorkOps.run(exportStart, "audit", line.apply("SQL_EXPORT_STARTED")).optBoolean("written"));
                st.executeUpdate("ALTER TABLE away RENAME TO audit_log");
            }
            check("  never another page's (a deletion's, the remote user's), nor the remote user's page an export's line",
                    WorkOps.run(exportStart, "audit", line.apply("SQL_EXPORT_DELETED")).has("refused")
                            && WorkOps.run(exportStart, "audit", line.apply("MYSQL_USER_OPEN")).has("refused")
                            && WorkOps.run(remote, "audit", line.apply("SQL_EXPORT_STARTED")).has("refused"));
            check("  a line whose detail breaks the line (a forged second line): refused",
                    WorkOps.run(exportStart, "audit", new JSONObject().put("action", "SQL_EXPORT_STARTED").put("detail", "database=shopdb\nowner|SQL_EXPORT_DELETED")).has("refused"));
            check("  a request that may only read: the download's line, never a change's",
                    WorkOps.run(download, "audit", line.apply("SQL_EXPORT_DOWNLOADED")).optBoolean("written")
                            && WorkOps.run(readingStart, "audit", line.apply("SQL_EXPORT_STARTED")).has("refused"));
            // The MySQL page (PAGES-SHAPE.md): of its changes only the processes killed are the work part's; restart,
            // my.cnf and the rest are root's, which writes their lines itself.
            String kill = WorkOps.open("/mysql_config_api", true, "owner", "s5e", "203.0.113.12", "panel.example.net");
            String mysqlRead = WorkOps.open("/mysql_config_api", false, "owner", "s5f", "203.0.113.12", "panel.example.net");
            check("the MySQL page's line: the processes killed, from a change; never a line of root's actions, nor from a reading",
                    WorkOps.run(kill, "audit", line.apply("MYSQL_PROCESSES_KILLED")).optBoolean("written")
                            && WorkOps.run(kill, "audit", line.apply("MYSQL_RESTARTED")).has("refused")
                            && WorkOps.run(kill, "audit", line.apply("MYSQL_MYCNF_SAVED")).has("refused")
                            && WorkOps.run(mysqlRead, "audit", line.apply("MYSQL_PROCESSES_KILLED")).has("refused"));
            WorkOps.close(kill);
            WorkOps.close(mysqlRead);
            java.util.List<String> rows = new java.util.ArrayList<>();
            try (java.sql.Statement st = org.daemoxcp.web.Main.dbManager.get_connection().createStatement();
                 java.sql.ResultSet rs = st.executeQuery("SELECT actor, action, ip FROM audit_log ORDER BY id")) {
                while (rs.next()) rows.add(rs.getString(1) + "|" + rs.getString(2) + "|" + rs.getString(3));
            }
            check("  written by root with the request's administrator and address (" + rows + ")", rows.equals(java.util.List.of(
                    "owner|SQL_EXPORT_STARTED|203.0.113.10", "owner|SQL_EXPORT_STARTED|203.0.113.10", "owner|SQL_EXPORT_DOWNLOADED|203.0.113.11",
                    "owner|MYSQL_PROCESSES_KILLED|203.0.113.12")));
            WorkOps.close(exportStart);
            WorkOps.close(readingStart);
            WorkOps.close(download);
        } finally {
            org.daemoxcp.web.Main.dbManager = auditBefore;
        }
        // MySQL's accounts and their own certificates (MYSQL-ACCOUNT-CERTS.md, 19/12/2026): only root signs, for the routes
        // that make, move, import into or delete an account, a name of the panel's form only, a request that may write.
        check("the accounts' certificates: asked only by the routes that make, move, import into or delete an account",
                WorkOps.OPS.get("mysql_account_require").routes().equals(Set.of("/insert_mysql_user_db", "/mysql_user_remote"))
                        && WorkOps.OPS.get("mysql_account_ready").routes().equals(Set.of("/api/sql/import/start"))
                        && WorkOps.OPS.get("mysql_account_forget").routes().equals(Set.of("/delete_mysql_user"))
                        && WorkOps.OPS.get("mysql_account_require").changing() && WorkOps.OPS.get("mysql_account_ready").changing()
                        && WorkOps.OPS.get("mysql_account_forget").changing());
        String made = WorkOps.open("/insert_mysql_user_db", true, "owner", "s8", "203.0.113.9", "panel.example.net");
        JSONObject[] badRequire = {
                WorkOps.run(made, "mysql_account_require", new JSONObject().put("user", "../x").put("open", true)),
                WorkOps.run(WorkOps.open("/insert_mysql_user_db", true, "owner", "s8b", "203.0.113.9", "panel.example.net"), "mysql_account_require",
                        new JSONObject().put("user", "user_ab12cd3").put("open", "yes")),
                WorkOps.run(WorkOps.open("/insert_mysql_user_db", true, "owner", "s8c", "203.0.113.9", "panel.example.net"), "mysql_account_require",
                        new JSONObject().put("user", "user_ab12cd3").put("open", true).put("site", "../site"))};
        check("  a name not of the panel's form, an 'open' that is not true or false, a site's name not of the panel's: refused",
                java.util.Arrays.stream(badRequire).allMatch(x -> x.has("refused")));
        check("  asked twice in one request: the second refused", WorkOps.run(made, "mysql_account_require",
                new JSONObject().put("user", "user_ab12cd3").put("open", true)).optString("refused").contains("already ran"));
        String forget = WorkOps.open("/delete_mysql_user", true, "owner", "s9", "203.0.113.9", "panel.example.net");
        check("  forget: a name not of the panel's form refused", WorkOps.run(forget, "mysql_account_forget", new JSONObject().put("user", "a b")).has("refused"));
        String readingDelete = WorkOps.open("/delete_mysql_user", false, "viewer", "s10", "203.0.113.9", "panel.example.net");
        check("  from a request that may only read: refused", WorkOps.run(readingDelete, "mysql_account_forget",
                new JSONObject().put("user", "user_ab12cd3")).has("refused"));
        check("  the site of an account changed only from its route, once per request; the sites to choose from read from the same",
                WorkOps.OPS.get("mysql_account_site").routes().equals(Set.of("/mysql_user_site")) && WorkOps.OPS.get("mysql_account_site").changing()
                        && WorkOps.OPS.get("mysql_sites").routes().equals(Set.of("/mysql_user_site")) && !WorkOps.OPS.get("mysql_sites").changing());
        String siteChange = WorkOps.open("/mysql_user_site", true, "owner", "s12", "203.0.113.9", "panel.example.net");
        check("  a name not of the panel's form refused", WorkOps.run(siteChange, "mysql_account_site", new JSONObject().put("user", "x y").put("site", "")).has("refused"));
        check("  asked twice in one request: the second refused", WorkOps.run(siteChange, "mysql_account_site",
                new JSONObject().put("user", "user_ab12cd3").put("site", "")).optString("refused").contains("already ran"));
        String siteBad = WorkOps.open("/mysql_user_site", true, "owner", "s13", "203.0.113.9", "panel.example.net");
        check("  a site's name not of the panel's form refused", WorkOps.run(siteBad, "mysql_account_site",
                new JSONObject().put("user", "user_ab12cd3").put("site", "a/b")).has("refused"));
        String siteRead = WorkOps.open("/mysql_user_site", false, "viewer", "s14", "203.0.113.9", "panel.example.net");
        check("  from a request that may only read: the change refused", WorkOps.run(siteRead, "mysql_account_site",
                new JSONObject().put("user", "user_ab12cd3").put("site", "")).has("refused"));
        for (String q : new String[]{siteChange, siteBad, siteRead}) WorkOps.close(q);
        java.util.function.Supplier<java.util.List<String>> sitesBefore = MysqlAccounts.sites;
        MysqlAccounts.sites = () -> java.util.List.of("shop.example.net");
        try {
            String unknownSite = WorkOps.open("/mysql_user_site", true, "owner", "s15", "203.0.113.9", "panel.example.net");
            check("  a site the panel does not have: said, nothing done", WorkOps.run(unknownSite, "mysql_account_site",
                    new JSONObject().put("user", "user_ab12cd3").put("site", "other.example.net")).optBoolean("unknown_site"));
            String unknownMade = WorkOps.open("/insert_mysql_user_db", true, "owner", "s16", "203.0.113.9", "panel.example.net");
            check("  nor a new account's clause made for it", WorkOps.run(unknownMade, "mysql_account_require", new JSONObject()
                    .put("user", "user_ab12cd3").put("open", false).put("site", "other.example.net")).optBoolean("unknown_site"));
            for (String q : new String[]{unknownSite, unknownMade}) WorkOps.close(q);
        } finally {
            MysqlAccounts.sites = sitesBefore;
        }
        // The certificates of the databases list (MysqlAccountState, MYSQL-ACCOUNT-CERTS.md 3.6): read by root for the
        // work part, which reads none; only from the list's route, a request that only reads may ask.
        check("  the accounts' certificates read only for the databases list, by a request that only reads",
                WorkOps.OPS.get("mysql_account_certs").routes().equals(Set.of("/get_mysql_user_db_list")) && !WorkOps.OPS.get("mysql_account_certs").changing()
                        && !WorkOps.OPS.get("mysql_account_certs").afterRequest());
        java.util.function.Function<java.util.List<String>, JSONObject> readerBefore = MysqlAccountState.reader;
        java.util.List<java.util.List<String>> certAsked = new java.util.ArrayList<>();
        MysqlAccountState.reader = names -> { certAsked.add(names); return new JSONObject().put("certs", new JSONObject()).put("port", 3306); };
        try {
            String certList = WorkOps.open("/get_mysql_user_db_list", false, "viewer", "s17", "203.0.113.9", "panel.example.net");
            JSONObject got = WorkOps.run(certList, "mysql_account_certs", new JSONObject().put("users", new org.json.JSONArray(java.util.List.of("user_ab12cd3", "user_ab12cd3", "db_shop"))));
            check("  certAsked for a list's names: each once, root's answer passed back", got.has("certs") && got.optInt("port") == 3306
                    && certAsked.size() == 1 && certAsked.get(0).equals(java.util.List.of("user_ab12cd3", "db_shop")));
            check("  a name not of the panel's form: the whole question refused, nothing read",
                    WorkOps.run(certList, "mysql_account_certs", new JSONObject().put("users", new org.json.JSONArray(java.util.List.of("user_ab12cd3", "x'y")))).has("refused") && certAsked.size() == 1);
            check("  a number in place of a name refused", WorkOps.run(certList, "mysql_account_certs", new JSONObject().put("users", new org.json.JSONArray().put(7))).has("refused") && certAsked.size() == 1);
            check("  no list refused", WorkOps.run(certList, "mysql_account_certs", new JSONObject()).has("refused") && certAsked.size() == 1);
            org.json.JSONArray many = new org.json.JSONArray();
            for (int i = 0; i <= MysqlAccountState.MAX_ACCOUNTS; i++) many.put("u" + i);
            check("  more names than a list holds refused", WorkOps.run(certList, "mysql_account_certs", new JSONObject().put("users", many)).has("refused") && certAsked.size() == 1);
            WorkOps.close(certList);
            String certOther = WorkOps.open("/mysql_user_site", true, "owner", "s18", "203.0.113.9", "panel.example.net");
            check("  from another route refused", WorkOps.run(certOther, "mysql_account_certs", new JSONObject().put("users", new org.json.JSONArray().put("user_ab12cd3"))).has("refused") && certAsked.size() == 1);
            WorkOps.close(certOther);
        } finally {
            MysqlAccountState.reader = readerBefore;
        }
        String readyImport = WorkOps.open("/api/sql/import/start", true, "owner", "s11", "203.0.113.9", "panel.example.net");
        check("  ready: a name not of the panel's form refused", WorkOps.run(readyImport, "mysql_account_ready", new JSONObject().put("user", "")).has("refused"));
        for (String q : new String[]{made, forget, readingDelete, readyImport}) WorkOps.close(q);

        // The import's file (stage 5): only a plain file of sql_imports, never through a link or another name.
        Path panelBefore = WorkPart.panelDir;
        Path panel = Files.createTempDirectory("work-ops-panel");
        WorkPart.panelDir = panel;
        Path imports = Files.createDirectories(WorkPart.sqlImports());
        try {
            String imp = WorkOps.open("/api/sql/import/start", true, "owner", "s6", "203.0.113.9", "panel.example.net");
            Path secret = Files.writeString(panel.resolve("secret.txt"), "root's");
            Files.createSymbolicLink(imports.resolve("link.sql"), secret);
            Files.createDirectory(imports.resolve("dir.sql"));
            Path twice = Files.writeString(imports.resolve("twice.sql"), "x");
            Files.createLink(panel.resolve("twice-elsewhere"), twice);
            for (String bad : new String[]{"../secret.txt", "a/b.sql", "", "link.sql", "dir.sql", "twice.sql", "missing.sql"})
                check("the import's file '" + bad + "': refused", WorkOps.run(imp, "take_import_file", new JSONObject().put("file", bad)).has("refused"));
            String me = System.getProperty("user.name");
            if ("root".equals(me)) {
                Path one = Files.writeString(imports.resolve("one.sql"), "SELECT 1;");
                Files.setPosixFilePermissions(one, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
                JSONObject t = WorkOps.run(imp, "take_import_file", new JSONObject().put("file", "one.sql"));
                var at = Files.readAttributes(one, java.nio.file.attribute.PosixFileAttributes.class);
                check("a plain file of root's: given to the work part, 0600 (" + at.owner().getName() + " " + java.nio.file.attribute.PosixFilePermissions.toString(at.permissions()) + ")",
                        t.optBoolean("taken") && WorkPart.USER.equals(at.owner().getName())
                        && "rw-------".equals(java.nio.file.attribute.PosixFilePermissions.toString(at.permissions())));
                check("  root's file behind the link untouched", "root".equals(Files.getOwner(secret).getName()));
            }
            String readOnly = WorkOps.open("/api/sql/import/start", false, "viewer", "s7", "203.0.113.9", "panel.example.net");
            check("with a request that may only read: refused", WorkOps.run(readOnly, "take_import_file", new JSONObject().put("file", "one.sql")).has("refused"));
        } finally {
            WorkPart.panelDir = panelBefore;
            try (var s = Files.walk(panel)) { s.sorted(java.util.Comparator.reverseOrder()).forEach(f -> f.toFile().delete()); }
        }

        // The passkey confirmation of a deletion: decided by root with the request's own address, never one the work
        // part names (stage 2; checked by name since stage 8's RootReductionTest).
        String byName = WorkOps.open("/delete_mysql_user", false, "owner", "s20", "203.0.113.9", "panel.example.net");
        String byAddress = WorkOps.open("/delete_mysql_user", false, "owner", "s21", "203.0.113.9", "203.0.113.5:2096");
        String elsewhere = WorkOps.open("/mysql_user_remote", true, "owner", "s22", "203.0.113.9", "panel.example.net");
        check("a passkey is possible through a name, a reading request enough (" + WorkOps.run(byName, "passkey_possible", null) + ")",
                WorkOps.run(byName, "passkey_possible", null).optBoolean("possible"));
        check("  not through an address (" + WorkOps.run(byAddress, "passkey_possible", null) + ")",
                !WorkOps.run(byAddress, "passkey_possible", null).optBoolean("possible", true));
        check("  and no challenge through an address: refused (" + WorkOps.run(byAddress, "passkey_challenge", null).optString("refused") + ")",
                WorkOps.run(byAddress, "passkey_challenge", null).has("refused"));
        check("  both refused for another route", WorkOps.run(elsewhere, "passkey_possible", null).has("refused")
                && WorkOps.run(elsewhere, "passkey_challenge", null).has("refused"));
        check("  both only read; the answer's check changes something", !WorkOps.OPS.get("passkey_possible").changing()
                && !WorkOps.OPS.get("passkey_challenge").changing() && WorkOps.OPS.get("passkey_verify").changing());
        WorkOps.close(byName);
        WorkOps.close(byAddress);
        WorkOps.close(elsewhere);

        System.out.println("\n== 3b. Kafka's turn, one for both parts ==");
        String k1 = WorkOps.open("/kafka_api", true, "owner", "s8", "203.0.113.9", "panel.example.net");
        String k2 = WorkOps.open("/kafka_api", true, "owner", "s9", "203.0.113.9", "panel.example.net");
        String kRead = WorkOps.open("/kafka_api", false, "viewer", "s10", "203.0.113.9", "panel.example.net");
        JSONObject t1 = WorkOps.run(k1, "kafka_turn", new JSONObject().put("label", "the changes to the topics"));
        check("taken for a changing request (" + t1 + "), held in root's KafkaOperation", !t1.has("busy") && !t1.has("refused")
                && KafkaOperation.holder() != null);
        JSONObject t2 = WorkOps.run(k2, "kafka_turn", new JSONObject().put("label", "a connector"));
        check("  another request meanwhile: busy, with who holds it (" + t2.optString("busy") + ")", t2.has("busy"));
        check("  a request that may only read: refused", WorkOps.run(kRead, "kafka_turn", new JSONObject().put("label", "x")).has("refused"));
        check("  a label with a line break: refused", WorkOps.run(k2, "kafka_turn", new JSONObject().put("label", "a\nb")).has("refused"));
        String rootTurn = "root-op";
        WorkOps.close(k1);
        check("released by root when its request ends, whatever the work part does", KafkaOperation.holder() == null);
        check("  and root's own operation takes it at once", KafkaOperation.take(rootTurn, "a reset") == null);
        JSONObject t3 = WorkOps.run(k2, "kafka_turn", new JSONObject().put("label", "a connector"));
        check("  while root holds it, the work part's request is told busy", t3.has("busy"));
        KafkaOperation.release(rootTurn);
        check("the MySQL host for a connector: read only, only for /kafka_api", !WorkOps.OPS.get("kafka_mysql_host").changing()
                && WorkOps.OPS.get("kafka_mysql_host").routes().equals(Set.of("/kafka_api")) && WorkOps.OPS.get("kafka_turn").changing());

        System.out.println("\n== 3c. Stage 4b: the turn kept for a job, given back early, and the connectors' files ==");
        String k3 = WorkOps.open("/kafka_api", true, "owner", "s11", "203.0.113.9", "panel.example.net");
        check("keeping a turn the request does not hold: refused", WorkOps.run(k3, "kafka_turn_keep", null).has("refused"));
        WorkOps.run(k3, "kafka_turn", new JSONObject().put("label", "a connector deleted with its topics"));
        check("a job keeps the request's turn", !WorkOps.run(k3, "kafka_turn_keep", null).has("refused"));
        WorkOps.close(k3);
        check("  the request ended: the turn is still held, for the job", KafkaOperation.holder() != null);
        String k4 = WorkOps.open("/kafka_api", true, "owner", "s12", "203.0.113.9", "panel.example.net");
        check("  another request is told busy", WorkOps.run(k4, "kafka_turn", new JSONObject().put("label", "x")).has("busy"));
        check("  the job gives it back after its request (" + WorkOps.run(k3, "kafka_turn_release", null) + ")", KafkaOperation.holder() == null);
        WorkOps.close(k4);
        check("a kept turn lapses: the next operation takes it", KafkaOperation.take("held", "a job") == null);
        KafkaOperation.keepUntil("held", System.currentTimeMillis() - 1);
        check("  (one kept until a moment ago is free)", KafkaOperation.holder() == null && KafkaOperation.take("next", "a reset") == null);
        KafkaOperation.release("next");
        String stream = WorkOps.open("/kafka_sse", true, "owner", "s13", "203.0.113.9", "panel.example.net");
        KafkaOperation.take("root-stream", "a connector created");
        WorkOps.holdTurn(stream, "root-stream");
        check("  before: root keeps the handlers' lock for the stream", !WorkOps.turnGivenBack(stream));
        check("a stream's creation gives root's turn back once Connect has the connector",
                !WorkOps.run(stream, "kafka_turn_release", null).has("refused") && KafkaOperation.holder() == null);
        check("  and root lets the other pages go on while the snapshot runs", WorkOps.turnGivenBack(stream) && !WorkOps.turnGivenBack(k4));
        WorkOps.close(stream);
        check("the stream's operations: the connector's file, Debezium's keystore, MySQL's switch; all changing ones only for it",
                WorkOps.OPS.get("kafka_connector_secret").routes().equals(Set.of("/kafka_sse"))
                && WorkOps.OPS.get("debezium_keystore").routes().equals(Set.of("/kafka_sse")) && WorkOps.OPS.get("debezium_keystore").changing()
                && WorkOps.OPS.get("kafka_connector_secret").changing() && !WorkOps.OPS.get("kafka_connector_secret").afterRequest()
                && WorkOps.OPS.get("kafka_connector_secret_remove").afterRequest()
                && WorkOps.OPS.get("kafka_connector_secret_remove").routes().equals(Set.of("/kafka_api", "/kafka_sse"))
                && WorkOps.OPS.get("mysql_require_client").routes().contains("/kafka_sse"));

        // A Kafka Connect of the test's own: it has "exists-1", nothing else.
        com.sun.net.httpserver.HttpServer connect = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        connect.createContext("/", ex -> {
            int status = ex.getRequestURI().getPath().equals("/connectors/exists-1") ? 200 : 404;
            byte[] b = (status == 200 ? "{\"name\":\"exists-1\"}" : "{}").getBytes();
            ex.sendResponseHeaders(status, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        connect.start();
        String baseBefore = KafkaConnect.base;
        Path authBefore = KafkaAuth.dir, etcBefore = KafkaAuth.etc;
        String groupBefore = KafkaAuth.group;
        Path kafkaEtc = Files.createTempDirectory("work-ops-kafka");
        // The files go to Kafka's group; on a system without Kafka to operator (FreeBSD's base system has it), as in
        // KafkaAuthTest. Since #220 a group that does not exist stops the write instead of leaving a file Kafka cannot read.
        try {
            kafkaEtc.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByGroupName("kafka");
        } catch (java.nio.file.attribute.UserPrincipalNotFoundException e) {
            KafkaAuth.group = "operator";
        }
        KafkaConnect.base = "http://127.0.0.1:" + connect.getAddress().getPort();
        KafkaAuth.etc = kafkaEtc;
        KafkaAuth.dir = Files.createDirectories(kafkaEtc.resolve("auth"));
        Files.writeString(kafkaEtc.resolve("server.properties"), "process.roles=broker,controller\n" + KafkaAuth.MARKER + "\n");
        try {
            String create = WorkOps.open("/kafka_sse", true, "owner", "s14", "203.0.113.9", "panel.example.net");
            String createRead = WorkOps.open("/kafka_sse", false, "viewer", "s15", "203.0.113.9", "panel.example.net");
            String apiTok = WorkOps.open("/kafka_api", true, "owner", "s16", "203.0.113.9", "panel.example.net");
            JSONObject ok = new JSONObject().put("connector", "new-1").put("password", "Pw:with=odd#chars!");
            check("a connector's file for /kafka_api: refused", WorkOps.run(apiTok, "kafka_connector_secret", ok).has("refused"));
            check("  for a request that may only read: refused", WorkOps.run(createRead, "kafka_connector_secret", ok).has("refused"));
            for (JSONObject bad : new JSONObject[]{new JSONObject().put("connector", "a/b").put("password", "x"),
                    new JSONObject().put("connector", "../x").put("password", "x"), new JSONObject().put("connector", "new-2").put("password", ""),
                    new JSONObject().put("connector", "new-2").put("password", "a\nb"), new JSONObject().put("connector", "new-2").put("password", "x".repeat(1025))})
                check("  " + bad.optString("connector") + " with a password of " + bad.optString("password").length() + " characters: refused",
                        WorkOps.run(create, "kafka_connector_secret", bad).has("refused"));
            check("  over the file of a connector Connect has: refused (" + WorkOps.run(create, "kafka_connector_secret",
                    new JSONObject().put("connector", "exists-1").put("password", "x")).optString("refused") + ")",
                    !Files.exists(KafkaAuth.dir.resolve("connector-exists-1.properties")));
            Path f = KafkaAuth.dir.resolve("connector-new-1.properties");
            String groupWanted = KafkaAuth.group;
            KafkaAuth.group = "no-such-group";
            JSONObject noGroup = WorkOps.run(create, "kafka_connector_secret", ok);
            KafkaAuth.group = groupWanted;
            check("a new connector's file when Kafka's group is missing: not written, no value for the configuration ("
                    + noGroup.optString("error", noGroup.optString("refused")) + ")", !Files.exists(f) && noGroup.optString("value").isEmpty());
            JSONObject w = WorkOps.run(create, "kafka_connector_secret", ok);
            Properties p = new Properties();
            if (Files.exists(f)) try (var in = Files.newBufferedReader(f)) { p.load(in); }
            check("a new connector's file: written by root, the configuration names it (" + w.optString("value") + ")",
                    ("${file:" + f + ":password}").equals(w.optString("value")) && "Pw:with=odd#chars!".equals(p.getProperty("password"))
                    && "rw-r-----".equals(java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(f))));
            check("  of Kafka's group (" + KafkaAuth.group + ")", Files.exists(f) && KafkaAuth.group.equals(Files.readAttributes(f,
                    java.nio.file.attribute.PosixFileAttributes.class, java.nio.file.LinkOption.NOFOLLOW_LINKS).group().getName()));
            Files.writeString(KafkaAuth.dir.resolve("connector-exists-1.properties"), "password=x\n");
            long t0 = System.currentTimeMillis();
            JSONObject still = WorkOps.run(apiTok, "kafka_connector_secret_remove", new JSONObject().put("connector", "exists-1"));
            check("removing the file of a connector Connect still has: refused after waiting for it (" + still.optString("refused") + ", "
                    + (System.currentTimeMillis() - t0) / 1000 + " s)", still.has("refused") && Files.exists(KafkaAuth.dir.resolve("connector-exists-1.properties")));
            WorkOps.close(apiTok);
            check("  once Connect no longer has it, even after the request (a job): removed",
                    WorkOps.run(apiTok, "kafka_connector_secret_remove", new JSONObject().put("connector", "new-1")).optBoolean("removed") && !Files.exists(f));
            check("  a name of another shape: refused", WorkOps.run(create, "kafka_connector_secret_remove", new JSONObject().put("connector", "../auth")).has("refused"));
            // A connector deleted by any path (the quick deletion, the failed ones, the full reset, the uninstall): its file
            // and the panel's row go with it; one Connect does not delete keeps its row.
            org.daemoxcp.web.db.DatabaseManager mainBefore = org.daemoxcp.web.Main.dbManager;
            org.daemoxcp.web.db.DatabaseManager rows = new org.daemoxcp.web.db.DatabaseManager("jdbc:sqlite:" + kafkaEtc.resolve("rows.db"));
            org.daemoxcp.web.Main.dbManager = rows;
            try {
                rows.insertKafkaConnector("exists-1", "a connector", "shop", "db_shop");
                rows.insertKafkaConnector("missing-1", "another", "blog", "db_blog");
                Files.writeString(KafkaAuth.dir.resolve("connector-exists-1.properties"), "password=x\n");
                boolean deleted = KafkaConnect.deleteWithItsUser("exists-1");
                boolean notDeleted = !KafkaConnect.deleteWithItsUser("missing-1");
                java.util.List<String> left = new java.util.ArrayList<>();
                for (JSONObject row : rows.kafkaRows("kafka_connectors")) left.add(row.optString("connector_name"));
                check("a connector deleted: its file and the panel's row go (rows left: " + left + ")", deleted && notDeleted
                        && left.equals(java.util.List.of("missing-1")) && !Files.exists(KafkaAuth.dir.resolve("connector-exists-1.properties")));
            } finally {
                org.daemoxcp.web.Main.dbManager = mainBefore;
            }
            WorkOps.close(create);
            WorkOps.close(createRead);
        } finally {
            connect.stop(0);
            KafkaConnect.base = baseBefore;
            KafkaAuth.dir = authBefore;
            KafkaAuth.etc = etcBefore;
            KafkaAuth.group = groupBefore;
            try (var s = Files.walk(kafkaEtc)) { s.sorted(java.util.Comparator.reverseOrder()).forEach(x -> x.toFile().delete()); }
        }

        System.out.println("\n== 3d. Why the socket could not be opened ==");
        // A clean install's first start (12/12/2026) said "could not be opened: null": the group was missing.
        String noGroup = WorkOps.whyNotOpened(new java.nio.file.attribute.UserPrincipalNotFoundException("daemoxcp_none"));
        String bare = WorkOps.whyNotOpened(new IOException()), said = WorkOps.whyNotOpened(new IOException("Permission denied"));
        check("a missing user or group: by its name (" + noGroup + ")", noGroup.endsWith(": no user or group daemoxcp_none") && noGroup.contains("ops.sock"));
        check("  an exception without a message: its kind, never \"null\" (" + bare + ")", bare.endsWith(": IOException") && !bare.contains("null"));
        check("  otherwise its message", said.endsWith(": Permission denied"));

        System.out.println("\n== 4. Over a real socket ==");
        Path dirBefore = WorkOps.runDir;
        Path dir = Files.createTempDirectory("work-ops-test");
        WorkOps.runDir = dir;
        RootChannel ch = RootChannel.open(WorkOps.socket(), null, null, WorkOps::serve);
        try {
            WorkOps.setCurrent(reading);
            JSONObject a = WorkOps.call("test_read", null);
            check("an answer, with the thread's token (" + a + ")", a.optBoolean("ok") && "viewer".equals(a.optString("admin")));
            String why = "";
            try { WorkOps.call("test_change", null); } catch (IOException e) { why = e.getMessage(); }
            check("a refusal is an IOException with its reason (" + why + ")", why.contains("refused") && why.contains("may only read"));
            WorkOps.setCurrent(fresh);
            AtomicReference<String> inJob = new AtomicReference<>();
            Runnable job = WorkOps.withToken(() -> inJob.set(WorkOps.currentToken()));
            WorkOps.setCurrent(null);
            Thread t = new Thread(job);
            t.start();
            t.join();
            check("a job keeps its request's token on its own thread", fresh.equals(inJob.get()) && WorkOps.currentToken() == null);
            boolean noToken = false;
            try { WorkOps.call("test_read", null); } catch (IOException e) { noToken = e.getMessage().contains("no request token"); }
            check("without a token on the thread: refused", noToken);
        } finally {
            ch.close();
        }
        String me = System.getProperty("user.name");
        RootChannel only = RootChannel.open(WorkOps.socket(), null, me.equals("root") ? "nobody" : "root", WorkOps::serve);
        try {
            WorkOps.setCurrent(reading);
            boolean nothing = false;
            try { WorkOps.call("test_read", null); } catch (IOException e) { nothing = true; }
            check("a socket that serves only another user's peer serves " + me + " nothing", nothing);
        } finally {
            only.close();
            WorkOps.setCurrent(null);
            WorkOps.runDir = dirBefore;
            Files.deleteIfExists(dir);
        }
        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
