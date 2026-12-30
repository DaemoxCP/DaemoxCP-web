package org.daemoxcp.web.handlers.system;

import org.daemoxcp.web.handlers.kafka.KafkaJob;
import org.daemoxcp.web.i18n.I18n;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The move to MySQL 8.4 in a job: the copy, the packages replaced, mysqld started again, the connectors paused and
 * resumed.
 *
 * <p>Split out of {@link SystemMysql84} (CLASS-SPLIT.md, stage 4).
 */
final class Mysql84Upgrade {

    private Mysql84Upgrade() {}

    /** The action "mysql84_upgrade". */
    static JSONObject actionMysql84Upgrade(SystemCall call) throws Exception {
        JSONObject req = call.req();
        JSONObject resp;
        // The confirmation is the target version typed by hand: an "are you sure?"
        // gets clicked by reflex, this does not. And it is the only irreversible step
        // of the whole panel.
        if (!"MIGRATE TO 8.4".equals(req.optString("confirm", ""))) {
            resp = new JSONObject().put("success", false).put("error", I18n.tr("server.common.confirmMissing"));
            return resp;
        }
        String id = "sys-mysql84-" + System.currentTimeMillis();
        String busy = org.daemoxcp.web.system.PackageQueue.take(id, I18n.tr("server.w.turn.my84"));
        if (busy != null) {
            resp = new JSONObject().put("success", false).put("error", busy);
            return resp;
        }
        // Already on 8.4: refused here, in the answer, with the words the job's first step would end it with. After
        // the turn, so that a move under way still answers that it is under way.
        boolean on84;
        try {
            on84 = "mysql84-server".equals(SystemMysql84.mysqlPkg("server"));
        } catch (RuntimeException e) {
            org.daemoxcp.web.system.PackageQueue.release(id);
            throw e;
        }
        if (on84) {
            org.daemoxcp.web.system.PackageQueue.release(id);
            resp = new JSONObject().put("success", false).put("error", I18n.tr("server.w.runMysql84UpgradeJob.2"));
            return resp;
        }
        KafkaJob j = new KafkaJob(id, "mysql84_upgrade", I18n.tr("server.w.my84.title"));
        SystemApi.sysJobs.put(id, j);
        org.daemoxcp.web.system.PackageQueue.start(id, "mysql84-upgrade", () -> runMysql84UpgradeJob(j));
        resp = new JSONObject().put("success", true).put("jobId", id).put("async", true);
        return resp;
    }

    /**
     * Path of mysqld, searched for and not hardwired: it changes from one package
     * to another.
     */
    static String mysqldBin() {
        String b = SystemApi.out("which mysqld 2>/dev/null");
        return b.isEmpty() ? "/usr/local/libexec/mysqld" : b;
    }

    private static boolean validConnectorName(String n) {
        return n != null && n.matches("[A-Za-z0-9._-]{1,120}");
    }

    /** Connectors currently registered in Kafka Connect. Empty if Connect does not respond. */
    static java.util.List<String> activeConnectors() {
        java.util.List<String> l = org.daemoxcp.web.system.KafkaConnect.connectors();
        return l == null ? new java.util.ArrayList<>() : l;
    }

    /** Waits until MySQL really stops responding. A "service stop" returns immediately. */
    static boolean waitMysqlStopped(KafkaJob job, int seconds) {
        for (int i = 0; i < seconds; i++) {
            if (!SystemApi.run("service mysql-server status") && !SystemApi.run("pgrep -qj none -x mysqld")) return true;
            try { Thread.sleep(1000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
            if (i % 10 == 9) job.appendLog(I18n.tr("server.w.waitMysqlStopped.1", java.util.Map.of("p", String.valueOf((i + 1)))));
        }
        return false;
    }

    /**
     * Waits until MySQL responds to queries again. It is not enough for the service to show
     * as started: at the first start 8.4 rewrites the data dictionary and in the meantime does
     * not accept connections. During the wait the tail of the error log is shown, so you can
     * see how far it has got instead of watching a bar that does not move.
     */
    static boolean waitMysqlReady(KafkaJob job, int seconds) {
        String log = SystemMysql84.mysqlErrorLog();
        for (int i = 0; i < seconds / 3; i++) {
            String v = SystemMysql84.mysqlOut("SELECT VERSION();");
            if (!v.isEmpty()) { job.appendLog("    " + I18n.tr("server.w.my84.answers", java.util.Map.of("v", String.valueOf(v)))); return true; }
            try { Thread.sleep(3000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
            if (i % 5 == 4) {
                job.appendLog(I18n.tr("server.w.waitMysqlReady.1", java.util.Map.of("p", String.valueOf(((i + 1) * 3)), "log", String.valueOf(log))));
                for (String l : SystemMysql84.errorLogTail(log).split("\n")) {
                    if (!l.trim().isEmpty()) job.appendLog("      " + l);
                }
            }
        }
        return false;
    }

    /** Pauses the given connectors. Not fatal: if Connect does not respond it carries on. */
    static void pauseConnectors(KafkaJob job, java.util.List<String> conn, boolean pause) {
        for (String c : conn) {
            if (!validConnectorName(c)) continue;
            String action = pause ? "pause" : "resume";
            org.daemoxcp.web.system.KafkaConnect.put(org.daemoxcp.web.system.KafkaConnect.connectorPath(c, "/" + action));
            job.appendLog("    " + c + ": " + (pause ? I18n.tr("server.w.my84.paused") : I18n.tr("server.w.my84.resumed")));
        }
    }

    /**
     * The inventory after the move against the one before: whether it raises no alarm, and its line in the job's log.
     * @param ok   no alarm: the counts the same or more, or the count before not read (the checks said so)
     * @param line the job's log line
     */
    record Inventory(boolean ok, String line) {}

    /**
     * The {@link Inventory} of a move; a count is -1 when it was not read, the copy in {@code backupDir}. Until
     * 18/12/2026 a count not read was 0: one before that the checks could not read made any count after "intact", and
     * one after not read was "objects missing" only by chance.
     */
    static Inventory inventory(long schemasBefore, long tablesBefore, long schemasAfter, long tablesAfter, String backupDir) {
        boolean readBefore = schemasBefore > 0 && tablesBefore >= 0, readAfter = schemasAfter > 0 && tablesAfter >= 0;
        if (!readAfter)
            return new Inventory(false, "    " + I18n.tr("server.w.my84.inventoryAfterNotRead", java.util.Map.of("dir", String.valueOf(backupDir))));
        if (!readBefore) return new Inventory(true, "    " + I18n.tr("server.w.my84.inventoryNotCompared"));
        if (schemasAfter < schemasBefore || tablesAfter < tablesBefore)
            return new Inventory(false, I18n.tr("server.w.runMysql84UpgradeJob.28", java.util.Map.of("backupDir", String.valueOf(backupDir))));
        return new Inventory(true, "    " + I18n.tr("server.w.my84.inventoryOk"));
    }

    /**
     * The real migration. The order of the steps is not negotiable: the cold copy exists only if
     * it is taken with the server stopped, and the server can be stopped only after pausing
     * the CDC, otherwise the connector goes down and must be set up again by hand.
     */
    private static void runMysql84UpgradeJob(KafkaJob job) {
        job.status = "running";
        final int TOTAL = 13;
        java.util.List<String> conn = new java.util.ArrayList<>();
        java.util.List<String> dependents = new java.util.ArrayList<>();
        String backupDir = "", dataDir = "", srvPkg = "", cliPkg = "";
        boolean mysqlStopped = false, packagesReplaced = false, reachedEnd = false;
        long schemasBefore = -1, tablesBefore = -1;
        java.util.Set<String> runningBefore = new java.util.HashSet<>();

        try {
            job.setProgress(1, TOTAL);
            job.appendLog("=== " + I18n.tr("server.w.my84.title") + " ===");
            job.appendLog("");
            job.appendLog(I18n.tr("server.w.runMysql84UpgradeJob.1", java.util.Map.of("total", String.valueOf(TOTAL))));
            JSONObject pf = Mysql84Preflight.mysql84Preflight();
            if (!pf.optBoolean("canProceed", false)) {
                job.status = "error";
                job.errorMessage = pf.optBoolean("alreadyDone", false)
                        ? I18n.tr("server.w.runMysql84UpgradeJob.2")
                        : I18n.tr("server.w.runMysql84UpgradeJob.3");
                JSONArray ck = pf.optJSONArray("checks");
                for (int i = 0; ck != null && i < ck.length(); i++) {
                    JSONObject c = ck.getJSONObject(i);
                    if (!"ok".equals(c.optString("level"))) {
                        job.appendLog("  [" + c.optString("level").toUpperCase() + "] "
                                + c.optString("label") + ": " + c.optString("detail"));
                    }
                }
                job.appendLog(I18n.tr("server.w.runMysql84UpgradeJob.4", java.util.Map.of("errorMessage", String.valueOf(job.errorMessage))));
                job.endTime = System.currentTimeMillis();
                return;
            }
            srvPkg = pf.optString("srvPkg", "");
            cliPkg = pf.optString("cliPkg", "");
            dataDir = pf.optString("dataDir", "/var/db/mysql");
            // -1 when the checks could not read them (null): never 0, which would make any count after "intact".
            schemasBefore = pf.isNull("schemaCount") ? -1 : pf.optLong("schemaCount", -1);
            tablesBefore = pf.isNull("tableCount") ? -1 : pf.optLong("tableCount", -1);
            dependents = SystemMysql84.jsonArrayToList(pf.optJSONArray("dependents") == null ? new JSONArray() : pf.getJSONArray("dependents"));
            conn = SystemMysql84.jsonArrayToList(pf.optJSONArray("connectors") == null ? new JSONArray() : pf.getJSONArray("connectors"));
            // The services running before anything is stopped: at the end only one of these that is down is a problem.
            // Until 18/12/2026 every service of the list had to run, and the move ended in an error on a server where
            // PHP runs only in its jails or Kafka is not installed (measured on the VM, the move itself all right).
            for (String s : SystemApi.SERVICES) if (SystemApi.run("service \"$1\" status", s)) runningBefore.add(s);
            JSONArray nativeUsers = pf.optJSONArray("nativePasswordUsers");
            boolean needsNativePlugin = nativeUsers != null && nativeUsers.length() > 0;
            job.appendLog(I18n.tr("server.w.runMysql84UpgradeJob.5", java.util.Map.of("srvPkg", String.valueOf(srvPkg))));
            job.appendLog(I18n.tr("server.w.runMysql84UpgradeJob.6", java.util.Map.of("schemasBefore", SystemMysql84.shown(schemasBefore), "tablesBefore", SystemMysql84.shown(tablesBefore))));

            // --- 2. CDC paused ---
            job.setProgress(2, TOTAL);
            job.appendLog("");
            job.appendLog(I18n.tr("server.w.runMysql84UpgradeJob.7", java.util.Map.of("total", String.valueOf(TOTAL))));
            if (conn.isEmpty()) job.appendLog(I18n.tr("server.w.runMysql84UpgradeJob.8"));
            else pauseConnectors(job, conn, true);

            // --- 3. Clean shutdown ---
            job.setProgress(3, TOTAL);
            job.appendLog("");
            job.appendLog("[3/" + TOTAL + "] " + I18n.tr("server.w.my84.stopping"));
            // Copied as root: only MySQL's own data folder, a real one of mysql's (security review 01/12/2026, F44); and
            // the copy is made by mysql (#283): a file of someone else's deeper inside would stop it half way, so it is
            // said now, with MySQL still running.
            if (!SystemMysql84.dataDirAllowed(dataDir) || !SystemMysql84.dataDirIsMysqls(dataDir))
                throw new IllegalStateException(I18n.tr("server.mysql.dataDirNotMysqls", java.util.Map.of("dir", dataDir)));
            String refusal = MysqlDataCopy.copyRefusal(dataDir, MysqlDataCopy.survey(dataDir));
            if (!refusal.isEmpty()) throw new IllegalStateException(refusal);
            SystemApi.run("service mysql-server stop");
            if (!waitMysqlStopped(job, 180)) {
                throw new IllegalStateException("MySQL did not stop within 180 seconds: stopping here. "
                        + "A copy taken while the server runs could not be restored.");
            }
            mysqlStopped = true;
            job.appendLog(I18n.tr("server.w.runMysql84UpgradeJob.9"));

            // --- 4. Cold copy: the only way back ---
            job.setProgress(4, TOTAL);
            job.appendLog("");
            job.appendLog(I18n.tr("server.w.runMysql84UpgradeJob.10", java.util.Map.of("total", String.valueOf(TOTAL))));
            String ts = java.time.LocalDateTime.now()
                    .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
            backupDir = Mysql84Backups.MYSQL84_BACKUP_ROOT + "/" + ts;
            if (!SystemApi.run("mkdir -p \"$1\"/pkg", backupDir)) {
                throw new IllegalStateException("cannot create " + backupDir);
            }
            SystemApi.run("cp -p \"$1\" \"$2\"/my.cnf", SystemApi.MYCNF, backupDir);
            // The names of the starting packages are written into the copy: this way going
            // back does not have to guess "mysql80" nor get it from somewhere else.
            SystemApi.run("printf '%s\\n%s\\n' \"$1\" \"$2\" > \"$3\"/packages.txt", srvPkg, cliPkg, backupDir);
            job.appendLog(I18n.tr("server.w.runMysql84UpgradeJob.11"));

            // The 8.0 packages are downloaded NOW: if one day the repository no longer
            // offered them (8.0 is at end of life), going back would be impossible.
            job.appendLog(I18n.tr("server.w.runMysql84UpgradeJob.12", java.util.Map.of("srvPkg", String.valueOf(srvPkg), "cliPkg", String.valueOf(cliPkg))));
            SystemApi.run("d=$1; shift; pkg fetch -y -o \"$d\"/pkg \"$@\" >/dev/null 2>&1", SystemMysql84.named(backupDir, srvPkg, cliPkg));
            String downloaded = SystemApi.out("find \"$1\"/pkg -name '*.pkg' 2>/dev/null | wc -l", backupDir).trim();
            job.appendLog("    " + I18n.tr("server.w.my84.pkgKept", java.util.Map.of("n", String.valueOf(downloaded), "dir", String.valueOf(backupDir))));

            // Measured again with MySQL stopped: these are the numbers the copy must have.
            MysqlDataCopy.Survey stopped = MysqlDataCopy.survey(dataDir);
            refusal = MysqlDataCopy.copyRefusal(dataDir, stopped);
            if (!refusal.isEmpty()) throw new IllegalStateException(refusal);
            if (!stopped.skipped().isEmpty())
                job.appendLog("    " + I18n.tr("server.w.my84.notCopied", java.util.Map.of("list", String.join(", ", stopped.skipped()))));
            long originalFiles = stopped.files(), originalBytes = stopped.bytes();
            job.appendLog("    " + I18n.tr("server.w.my84.copying", java.util.Map.of("dir", String.valueOf(dataDir), "n", String.valueOf(originalFiles), "mb", String.valueOf(originalBytes / 1024 / 1024))));
            long t0 = System.currentTimeMillis();
            // By mysql, never by root (#283): the copy's folders passable, the copy's own folder mysql's. What cp says is
            // in the error: it is the only trace of what went wrong in a step that is not repeated.
            MysqlDataCopy.Outcome passable = MysqlDataCopy.passable(Mysql84Backups.MYSQL84_BACKUP_ROOT, backupDir);
            if (!passable.ok()) throw new IllegalStateException(passable.error() + ": not going on without a way back");
            MysqlDataCopy.Outcome copied = MysqlDataCopy.copy(dataDir, backupDir + "/datadir");
            if (!copied.ok()) throw new IllegalStateException(copied.error() + ": not going on without a way back");
            // sync before measuring, and not only to measure correctly: a backup copy
            // that still lives in the cache is not a backup copy. From here on the
            // database is uninstalled, so it must already be on disk.
            SystemApi.run("sync");
            long copyFiles = Mysql84Preflight.countFiles(backupDir + "/datadir"), copyBytes = Mysql84Preflight.logicalBytes(backupDir + "/datadir");
            if (copyFiles < 0 || copyBytes < 0) {
                throw new IllegalStateException("the copy could not be read to measure it: not going on without a way back");
            }
            if (copyFiles != originalFiles || copyBytes != originalBytes) {
                throw new IllegalStateException("the copy does not match the original: "
                        + copyFiles + " files / " + copyBytes + " bytes against "
                        + originalFiles + " files / " + originalBytes + " bytes. Stopping: a partial "
                        + "copy is not a restore point.");
            }
            if (!SystemApi.run("test -f \"$1\"/datadir/ibdata1", backupDir)) {
                throw new IllegalStateException("ibdata1, the InnoDB system tablespace, is missing from the copy: "
                        + "it is not a restorable data folder");
            }
            // Fingerprint of the copy: the "Copies" section verifies it again instead of just
            // noting that the folder exists.
            // The data folder too (security review 01/12/2026, F44): the way back puts the copy only where it was taken.
            SystemApi.run("printf '%s\\n%s\\n%s\\n' \"$1\" \"$2\" \"$3\" > \"$4\"/manifest.txt",
                    String.valueOf(originalFiles), String.valueOf(originalBytes), dataDir, backupDir);
            job.appendLog(I18n.tr("server.w.runMysql84UpgradeJob.13", java.util.Map.of("copyFiles", String.valueOf(copyFiles), "p", String.valueOf((copyBytes / 1024 / 1024)), "p2", String.valueOf(((System.currentTimeMillis() - t0) / 1000)))));
            job.result.put("backupDir", backupDir);

            // --- 5. Replacing the packages ---
            job.setProgress(5, TOTAL);
            job.appendLog("");
            job.appendLog("[5/" + TOTAL + "] " + I18n.tr("server.w.my84.replacing"));
            // A name that is empty (no client package) is left out, as the line of before had nothing there.
            SystemApi.run("pkg unlock -y \"$@\"", SystemMysql84.named(srvPkg));
            SystemApi.run("pkg unlock -y \"$@\"", SystemMysql84.named(cliPkg));
            job.appendLog(I18n.tr("server.w.runMysql84UpgradeJob.14"));
            // -f is deliberate: without it, pkg would take away everything that depends on the
            // MySQL client (the PHP extensions first). It is the "a service disappeared from
            // the panel" scenario that must not happen again.
            String del = SystemApi.out("pkg delete -f -y \"$@\" 2>&1", SystemMysql84.named(srvPkg, cliPkg));
            for (String l : del.split("\n")) if (!l.trim().isEmpty()) job.appendLog("    " + l);
            packagesReplaced = true;
            String ins = SystemApi.out("pkg install -y mysql84-server mysql84-client 2>&1");
            for (String l : ins.split("\n")) if (!l.trim().isEmpty()) job.appendLog("    " + l);
            if (!SystemApi.run("pkg info -e mysql84-server") || !SystemApi.run("pkg info -e mysql84-client")) {
                throw new IllegalStateException("the 8.4 installation failed: the data is intact in "
                        + dataDir + " and the copy is in " + backupDir + ". Use the return to 8.0.");
            }
            String verBin = SystemApi.out("\"$1\" --version 2>/dev/null", mysqldBin());
            job.appendLog(I18n.tr("server.w.runMysql84UpgradeJob.15", java.util.Map.of("verBin", String.valueOf(verBin))));
            if (!verBin.contains("8.4")) {
                throw new IllegalStateException("the installed mysqld is not an 8.4: " + verBin);
            }

            // --- 6. Nothing must be left behind ---
            job.setProgress(6, TOTAL);
            job.appendLog("");
            job.appendLog(I18n.tr("server.w.runMysql84UpgradeJob.16", java.util.Map.of("total", String.valueOf(TOTAL))));
            java.util.List<String> lost = new java.util.ArrayList<>();
            for (String d : dependents) {
                if (SystemApi.validPkg(d) && !SystemApi.run("pkg info -e \"$1\"", d)) lost.add(d);
            }
            if (!lost.isEmpty()) {
                job.appendLog("    " + I18n.tr("server.w.my84.lost", java.util.Map.of("list", String.valueOf(String.join(", ", lost)))));
                job.appendLog(I18n.tr("server.w.runMysql84UpgradeJob.17"));
            } else {
                job.appendLog(I18n.tr("server.w.runMysql84UpgradeJob.18", java.util.Map.of("size", String.valueOf(dependents.size()))));
            }

            // --- 7. my.cnf: restore and adjustment ---
            job.setProgress(7, TOTAL);
            job.appendLog("");
            job.appendLog(I18n.tr("server.w.runMysql84UpgradeJob.19", java.util.Map.of("total", String.valueOf(TOTAL))));
            // pkg may have rewritten or removed my.cnf: the good one is ours, already validated.
            if (SystemApi.run("test -f \"$1\"/my.cnf", backupDir)) {
                SystemApi.run("cp -p \"$1\"/my.cnf \"$2\"", backupDir, SystemApi.MYCNF);
                SystemApi.run("chmod 644 " + SystemApi.MYCNF);
                job.appendLog(I18n.tr("server.w.runMysql84UpgradeJob.20"));
            }
            if (needsNativePlugin) {
                boolean ok = Mysql84Config.addMysqldDirective("mysql-native-password=ON",
                        "added by the panel: in 8.4 the mysql_native_password plugin is no longer on by default, "
                        + "and without this line the accounts that use it could no longer sign in");
                job.appendLog("    mysql-native-password=ON " + (ok ? I18n.tr("server.w.my84.added") : I18n.tr("server.w.runMysql84UpgradeJob.22"))
                        + " (" + I18n.tr("server.w.my84.nativeUsers", java.util.Map.of("n", String.valueOf(nativeUsers.length()))) + ")");
            }

            // --- 8. The new mysqld must accept the configuration BEFORE starting ---
            job.setProgress(8, TOTAL);
            job.appendLog("");
            job.appendLog(I18n.tr("server.w.runMysql84UpgradeJob.23", java.util.Map.of("total", String.valueOf(TOTAL))));
            if (!Mysql84Config.healConfigForNewMysqld(job)) {
                throw new IllegalStateException("mysqld 8.4 does not accept my.cnf. The data was not touched: "
                        + "fix the configuration, or use the return to 8.0 (copy in " + backupDir + ").");
            }

            // --- 9. First start: this is where the data dictionary upgrade happens ---
            job.setProgress(9, TOTAL);
            job.appendLog("");
            job.appendLog(I18n.tr("server.w.runMysql84UpgradeJob.24", java.util.Map.of("total", String.valueOf(TOTAL))));
            SystemApi.run("service mysql-server start");
            if (!waitMysqlReady(job, 600)) {
                throw new IllegalStateException("MySQL 8.4 did not answer within 10 minutes. See "
                        + SystemMysql84.mysqlErrorLog() + ". The copy to go back is in " + backupDir + ".");
            }
            mysqlStopped = false;

            // --- 10. Is it really 8.4, and is all the data there? ---
            job.setProgress(10, TOTAL);
            job.appendLog("");
            job.appendLog(I18n.tr("server.w.runMysql84UpgradeJob.25", java.util.Map.of("total", String.valueOf(TOTAL))));
            String newVersion = SystemMysql84.mysqlOut("SELECT VERSION();");
            if (!newVersion.startsWith("8.4")) {
                throw new IllegalStateException("after the start the version is " + newVersion + ", not an 8.4");
            }
            job.appendLog("    SELECT VERSION() = " + newVersion);
            long schemasAfter = SystemMysql84.count(SystemMysql84.mysqlOut("SELECT COUNT(*) FROM information_schema.schemata;"));
            long tablesAfter = SystemMysql84.count(SystemMysql84.mysqlOut("SELECT COUNT(*) FROM information_schema.tables "
                    + "WHERE table_schema NOT IN ('information_schema','performance_schema','mysql','sys');"));
            job.appendLog(I18n.tr("server.w.runMysql84UpgradeJob.26", java.util.Map.of("schemasBefore", SystemMysql84.shown(schemasBefore), "schemasAfter", SystemMysql84.shown(schemasAfter))));
            job.appendLog(I18n.tr("server.w.runMysql84UpgradeJob.27", java.util.Map.of("tablesBefore", SystemMysql84.shown(tablesBefore), "tablesAfter", SystemMysql84.shown(tablesAfter))));
            Inventory inventory = inventory(schemasBefore, tablesBefore, schemasAfter, tablesAfter, backupDir);
            boolean inventoryOk = inventory.ok();
            job.appendLog(inventory.line());

            // --- 11. Protecting again ---
            job.setProgress(11, TOTAL);
            job.appendLog("");
            job.appendLog("[11/" + TOTAL + "] " + I18n.tr("server.w.my84.relocking"));
            boolean l1 = SystemApi.run("pkg lock -y mysql84-server"), l2 = SystemApi.run("pkg lock -y mysql84-client");
            job.appendLog("    mysql84-server: " + (l1 ? I18n.tr("server.w.my84.locked") : I18n.tr("server.w.runMysql84UpgradeJob.29")));
            job.appendLog("    mysql84-client: " + (l2 ? I18n.tr("server.w.my84.locked") : I18n.tr("server.w.runMysql84UpgradeJob.29")));

            // --- 12. CDC running again ---
            job.setProgress(12, TOTAL);
            job.appendLog("");
            job.appendLog(I18n.tr("server.w.runMysql84UpgradeJob.30", java.util.Map.of("total", String.valueOf(TOTAL))));
            pauseConnectors(job, conn, false);
            for (String c : conn) {
                if (!validConnectorName(c)) continue;
                String st = org.daemoxcp.web.system.KafkaConnect.get(org.daemoxcp.web.system.KafkaConnect.connectorPath(c, "/status")).body().replace(" ", "");
                if (st.contains("\"state\":\"FAILED\"")) {
                    job.appendLog(I18n.tr("server.w.runMysql84UpgradeJob.31", java.util.Map.of("c", String.valueOf(c))));
                    org.daemoxcp.web.system.KafkaConnect.post(org.daemoxcp.web.system.KafkaConnect.connectorPath(c, "/tasks/0/restart"), "");
                    try { Thread.sleep(5000); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
                    st = org.daemoxcp.web.system.KafkaConnect.get(org.daemoxcp.web.system.KafkaConnect.connectorPath(c, "/status")).body().replace(" ", "");
                }
                job.appendLog("    " + c + ": " + (st.contains("FAILED") ? I18n.tr("server.w.my84.stillFailed") : I18n.tr("server.w.my84.taskRunning")));
            }

            // --- 13. No other service must have gone down ---
            job.setProgress(13, TOTAL);
            job.appendLog("");
            job.appendLog(I18n.tr("server.w.runMysql84UpgradeJob.32", java.util.Map.of("total", String.valueOf(TOTAL))));
            // The final count must take into account EVERYTHING that went wrong along
            // the way, not only the services. An inventory that has lost tables or a
            // failed re-protection have already been written to the log: if they did not reach
            // the outcome, the panel would say "completed" on top of a serious problem.
            boolean alarm = !lost.isEmpty() || !inventoryOk || !l1 || !l2;
            for (String s : SystemApi.SERVICES) {
                boolean running = SystemApi.run("service \"$1\" status", s);
                boolean before = runningBefore.contains(s);
                job.appendLog("    " + s + ": " + (running ? I18n.tr("server.w.active")
                        : before ? I18n.tr("server.w.runMysql84UpgradeJob.33") : I18n.tr("server.w.my84.notRunningBefore")));
                if (!running && before) alarm = true;
            }

            reachedEnd = true;
            job.appendLog("");
            if (alarm) {
                job.status = "error";
                job.errorMessage = I18n.tr("server.w.runMysql84UpgradeJob.34");
            } else {
                job.status = "completed";
                job.appendLog("=== " + I18n.tr("server.w.my84.inService", java.util.Map.of("v", String.valueOf(newVersion))) + " ===");
                job.appendLog(I18n.tr("server.w.runMysql84UpgradeJob.35", java.util.Map.of("backupDir", String.valueOf(backupDir), "p", String.valueOf((copyBytes / 1024 / 1024)))));
                job.appendLog(I18n.tr("server.w.runMysql84UpgradeJob.36"));
            }
        } catch (Exception e) {
            job.status = "error";
            job.errorMessage = e.getMessage();
            job.appendLog("");
            job.appendLog(I18n.tr("server.w.runMysql84UpgradeJob.37", java.util.Map.of("message", String.valueOf(e.getMessage()))));
        } finally {
            // Safety net. Two different cases, and they must be told apart, because the right
            // action is the opposite: if the packages have NOT been touched you can simply
            // turn 8.0 back on; if they have, turning it back on is not possible and the only
            // useful thing is to say clearly where the copy is and what to do.
            if (!reachedEnd) {
                if (mysqlStopped && !packagesReplaced) {
                    job.appendLog("");
                    job.appendLog(I18n.tr("server.w.runMysql84UpgradeJob.38"));
                    SystemApi.run("service mysql-server start");
                    job.appendLog("  MySQL: " + (waitMysqlReady(job, 120) ? I18n.tr("server.w.runMysql84UpgradeJob.39") : I18n.tr("server.w.runMysql84UpgradeJob.40", java.util.Map.of("mysqlErrorLog", String.valueOf(SystemMysql84.mysqlErrorLog())))));
                } else if (packagesReplaced) {
                    job.appendLog("");
                    job.appendLog(I18n.tr("server.w.runMysql84UpgradeJob.41"));
                    if (!backupDir.isEmpty()) {
                        job.appendLog(I18n.tr("server.w.runMysql84UpgradeJob.42", java.util.Map.of("backupDir", String.valueOf(backupDir))));
                        job.appendLog(I18n.tr("server.w.runMysql84UpgradeJob.43"));
                        job.appendLog(I18n.tr("server.w.runMysql84UpgradeJob.44"));
                    }
                }
                // The connectors must be resumed anyway: leaving them paused silently
                // means CDC stopped without anyone noticing.
                if (!conn.isEmpty()) {
                    job.appendLog(I18n.tr("server.w.runMysql84UpgradeJob.45"));
                    pauseConnectors(job, conn, false);
                }
            }
            job.endTime = System.currentTimeMillis();
        }
    }
}
