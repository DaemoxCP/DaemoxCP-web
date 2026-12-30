package org.daemoxcp.web;

import java.io.*;
import org.daemoxcp.web.db.DatabaseManager;

/**
 * The work part's process (ROOT-REDUCTION.md): daemoxcp_work, started by the root part with --work-part, its
 * database, its secrets, its routes and the root part's internal calls.
 *
 * <p>Split out of {@link Main} (CLASS-SPLIT.md, stage 4).
 */
final class WorkPartMain {

    private WorkPartMain() {}

    /**
     * The work part (--work-part, ROOT-REDUCTION.md stage 1), as daemoxcp_work, started by the root part (WorkPart): its
     * own folder (work/), its own secrets file, its own database; no system command, no port, no session of its own. It
     * serves on its socket the work routes the root part forwards and the root part's internal calls. Its exit code:
     * daemon(8) starts it again if it stops.
     */
    static int runWorkPart() {
        System.out.println("Starting the work part");   // the update program looks for it: what is said from here on, this start said
        org.daemoxcp.web.util.Shell.workPartOnly();
        java.nio.file.Path tmp = java.nio.file.Path.of("work", "tmp");
        try {
            java.nio.file.Files.createDirectories(tmp);
            java.nio.file.Files.setPosixFilePermissions(tmp, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
        } catch (IOException | UnsupportedOperationException e) {
            System.out.println("Work part: its temporary folder " + tmp.toAbsolutePath() + " could not be prepared: " + e.getMessage());
            return 1;
        }
        org.daemoxcp.web.security.PanelSecrets.useWorkPartFile();
        // No panel's database here: the cookie's name and the rest of the configuration keep their defaults.
        org.daemoxcp.web.webserver.WebConfig.useSource(org.json.JSONObject::new);
        Main.dbManager = new DatabaseManager(org.daemoxcp.web.system.WorkPart.DATABASE_URL);
        // Its database 0600 whatever the umask it inherited (a start from a shell with 022 made it 0644): SQLite gives its
        // -wal and -shm the database's mode. The folder stays 0700 too.
        try {
            java.nio.file.Path work = java.nio.file.Path.of("work");
            java.nio.file.Files.setPosixFilePermissions(work, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
            for (String f : new String[]{"work.db", "work.db-wal", "work.db-shm", "work.db-journal"}) {
                java.nio.file.Path p = work.resolve(f);
                if (java.nio.file.Files.isRegularFile(p, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                    java.nio.file.Files.setPosixFilePermissions(p, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
            }
        } catch (IOException | UnsupportedOperationException e) {
            System.out.println("Work part: its files' permissions not set: " + e.getMessage());
        }
        org.daemoxcp.web.system.TimeSetup.follow();
        Main.sessionsManager = new org.daemoxcp.web.webserver.ForwardedSessions();
        // What its handlers ask the root part for (WorkOps): the copy before a deletion, the passkey confirmation.
        org.daemoxcp.web.system.DeleteDatabase.useWorkPart();
        // Its sites' pages ask Cloudflare here (SITES-OUT-OF-ROOT.md stage 6c), where the tokens are.
        org.daemoxcp.web.system.CloudflareDns.useWorkPart();
        // The release a panel update downloaded before this start: already copied by the update program (ReleaseDownload).
        org.daemoxcp.web.system.ReleaseDownload.clearAtStart();
        java.util.Map<String, org.daemoxcp.web.webserver.WorkChannel.Internal> internal = java.util.Map.ofEntries(
                java.util.Map.entry("ping", a -> new org.json.JSONObject().put("user", System.getProperty("user.name")).put("pid", ProcessHandle.current().pid())),
                // Cloudflare for root (SITES-OUT-OF-ROOT.md stage 6b): an order's TXT records and its name servers' answers,
                // the "New site" form's look-up, a subdomain's records, a site's records at its deletion. The tokens stay here.
                java.util.Map.entry(org.daemoxcp.web.system.CloudflareDns.CALL, org.daemoxcp.web.system.CloudflareDns::serve),
                java.util.Map.entry("rows", org.daemoxcp.web.system.WorkTables::rows),
                java.util.Map.entry("import_rows", org.daemoxcp.web.system.WorkTables::importRows),
                // MySQL installed again, or put back, from the terminal: the list of its users follows it (MysqlReinstall).
                java.util.Map.entry("swap_mysql_users", org.daemoxcp.web.system.WorkTables::swapMysqlUsers),
                // A site deleted (root's SiteOps): the accounts it used no longer have a site (MYSQL-ACCOUNT-CERTS.md).
                java.util.Map.entry("mysql_users_site_gone", a -> {
                    String site = a.optString("site", "");
                    if (!org.daemoxcp.web.security.SafeNames.site(site)) throw new IllegalArgumentException("not a site's name");
                    return new org.json.JSONObject().put("cleared", Main.dbManager.clearMysqlUsersSite(site));
                }),
                // The first start after the move from FreeBSD Web Panel (root's SitesBeforeUpdate): the accounts of before
                // given the site whose files name their certificate, each only when it has none.
                java.util.Map.entry(org.daemoxcp.web.system.SitesBeforeUpdate.CALL, org.daemoxcp.web.system.SitesBeforeUpdate::serve),
                // The root part's connector creation and deletion (stage 4, until they move too): the row, checked here.
                java.util.Map.entry("kafka_connector_put", a -> {
                    org.json.JSONObject row = new org.json.JSONObject(a.toString()).put("id", 1);
                    if (!org.daemoxcp.web.system.WorkTables.validKafkaConnectorRow(row)) throw new IllegalArgumentException("not a connector's row");
                    return new org.json.JSONObject().put("done", Main.dbManager.insertKafkaConnector(a.getString("connector_name"),
                            a.optString("description"), a.optString("topic_prefix"), a.optString("database_name")));
                }),
                java.util.Map.entry("kafka_connector_delete", a -> {
                    String name = a.optString("connector_name", "");
                    if (!org.daemoxcp.web.system.WorkTables.validKafkaConnectorRow(new org.json.JSONObject().put("id", 1).put("connector_name", name)))
                        throw new IllegalArgumentException("not a connector's name");
                    return new org.json.JSONObject().put("done", Main.dbManager.deleteKafkaConnector(name));
                }),
                // What root needs from the Internet (stage 7): fetched here, checked again by root before it is used.
                java.util.Map.entry("cloudflare_lists", a -> org.daemoxcp.web.system.TrustedProxy.downloadOfficial()),
                java.util.Map.entry("release_check", org.daemoxcp.web.system.ReleaseCheck::checkFor),
                java.util.Map.entry(org.daemoxcp.web.system.FreebsdSupport.CALL, org.daemoxcp.web.system.FreebsdSupport::readFor),
                // The panel's update (ONE-CLICK-UPDATE.md, decision 1): the release's four files into the hand-off folder,
                // which root's update program copies and checks; root never downloads them itself.
                java.util.Map.entry(org.daemoxcp.web.system.ReleaseDownload.CALL, org.daemoxcp.web.system.ReleaseDownload::downloadFor),
                // The root part's restart waits for the work part's jobs too (RunningWork).
                java.util.Map.entry("running_work", a -> {
                    String w = org.daemoxcp.web.system.RunningWork.first();
                    return w == null ? new org.json.JSONObject() : new org.json.JSONObject().put("work", w);
                }));
        org.daemoxcp.web.system.HalfMade.clean(org.daemoxcp.web.system.WorkPart.sqlExports());
        try {
            org.daemoxcp.web.webserver.WorkChannel.open(org.daemoxcp.web.system.WorkPart.socket(), "root",
                    org.daemoxcp.web.webserver.Routes.workRoutes(), internal);
        } catch (IOException e) {
            System.out.println("Work part: its socket " + org.daemoxcp.web.system.WorkPart.socket() + " could not be opened: " + e.getMessage());
            return 1;
        }
        System.out.println(org.daemoxcp.web.system.Product.NAME + " work part as " + System.getProperty("user.name") + ", pid "
                + ProcessHandle.current().pid() + ", routes " + org.daemoxcp.web.system.WorkPart.ROUTES + ", no system commands");
        System.out.flush();
        try {
            new java.util.concurrent.CountDownLatch(1).await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return 0;
    }
}
