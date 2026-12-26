package org.daemoxcp.web.handlers.system;

import org.daemoxcp.web.handlers.kafka.KafkaJob;
import org.daemoxcp.web.i18n.I18n;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The copies made before the move to MySQL 8.4: listed, deleted, and the way back to 8.0 from one of them.
 *
 * <p>Split out of {@link SystemMysql84} (CLASS-SPLIT.md, stage 4).
 */
final class Mysql84Backups {

    private Mysql84Backups() {}


    // ==================== MySQL 8.0 -> 8.4 migration ====================
    //
    // Why a dedicated procedure is needed and a "pkg upgrade" is not enough: on FreeBSD
    // 8.0 and 8.4 are TWO DIFFERENT PACKAGES in conflict with each other (mysql80-server
    // and mysql84-server install the same files). There is no upgrade that takes you
    // from one to the other: the first must be removed and the second installed, and in
    // that window the database is left without binaries.
    //
    // And it is a step WITH NO WAY BACK: at the first start 8.4 rewrites the data
    // dictionary, and an 8.0 can no longer open those files. The only possible way back
    // is a cold copy of the data folder taken with the server stopped. That is why the
    // copy is not an optional step to tick: the panel makes it, inside the job, always.

    static final String MYSQL84_BACKUP_ROOT = "/var/db/panel-mysql84";

    /** The action "mysql84_backups". */
    static JSONObject actionMysql84Backups(SystemCall call) throws Exception {
        JSONObject resp;
        resp = mysql84Backups(MYSQL84_BACKUP_ROOT); return resp;
    }

    /** The action "mysql84_rollback". */
    static JSONObject actionMysql84Rollback(SystemCall call) throws Exception {
        JSONObject req = call.req();
        JSONObject resp;
        String bid = req.optString("backupId", "");
        if (!"BACK TO 8.0".equals(req.optString("confirm", ""))) {
            resp = new JSONObject().put("success", false).put("error", I18n.tr("server.common.confirmMissing"));
            return resp;
        }
        if (!validBackupId(bid)) {
            resp = new JSONObject().put("success", false).put("error", I18n.tr("server.w.System_API.4"));
            return resp;
        }
        String id = "sys-mysql80-" + System.currentTimeMillis();
        String busy = org.daemoxcp.web.system.PackageQueue.take(id, I18n.tr("server.w.turn.rollback"));
        if (busy != null) {
            resp = new JSONObject().put("success", false).put("error", busy);
            return resp;
        }
        KafkaJob j = new KafkaJob(id, "mysql84_rollback", I18n.tr("server.w.job.rollback"));
        SystemApi.sysJobs.put(id, j);
        final String fb = bid;
        org.daemoxcp.web.system.PackageQueue.start(id, "mysql84-rollback", () -> runMysql84RollbackJob(j, fb));
        resp = new JSONObject().put("success", true).put("jobId", id).put("async", true);
        return resp;
    }

    /** The action "mysql84_backup_delete". */
    static JSONObject actionMysql84BackupDelete(SystemCall call) throws Exception {
        JSONObject req = call.req();
        JSONObject resp;
        // Deleting a copy frees several GB, and it is exactly the kind of command
        // that can make something disappear: the path is rebuilt by the panel starting
        // from an identifier that must be a date-time, never a free path.
        String bid = req.optString("backupId", "");
        if (!"DELETE".equals(req.optString("confirm", "")) || !validBackupId(bid)) {
            resp = new JSONObject().put("success", false)
                    .put("error", I18n.tr("server.w.System_API.5"));
            return resp;
        }
        String dir = MYSQL84_BACKUP_ROOT + "/" + bid;
        if (!SystemApi.run("test -d \"$1\"", dir)) {
            resp = new JSONObject().put("success", false).put("error", I18n.tr("server.w.System_API.6"));
            return resp;
        }
        boolean ok = SystemApi.run("rm -rf \"$1\"", dir);
        resp = new JSONObject().put("success", ok)
                .put("output", ok ? I18n.tr("server.w.System_API.7", java.util.Map.of("bid", String.valueOf(bid))) : "")
                .put("error", ok ? "" : I18n.tr("server.w.System_API.8"));
        return resp;
    }

    /**
     * How many copies to go back to 8.0 are there, by their folders alone (whether each is good is the list's job): while
     * there is one, the Updates page keeps MySQL's row, or its "Back to 8.0" could not be reached after the move.
     */
    static int count(String root) {
        String[] names = new java.io.File(root).list((d, n) -> n.matches("[0-9]{8}-[0-9]{6}"));
        return names == null ? 0 : names.length;
    }

    /** Copies available for going back to 8.0 under {@code root} (MYSQL84_BACKUP_ROOT; a test's folder), most recent first. */
    static JSONObject mysql84Backups(String root) {
        JSONArray arr = new JSONArray();
        String l = SystemApi.out("ls -1 \"$1\" 2>/dev/null | sort -r", root);
        for (String n : l.split("\n")) {
            String t = n.trim();
            if (!t.matches("[0-9]{8}-[0-9]{6}")) continue;
            String dir = root + "/" + t;
            // "Usable" is a claim, and it must be verified instead of inferred
            // from the existence of a folder: the copy is checked again against the
            // fingerprint written when it was taken. A copy that shows as good here and
            // then does not restore would be the worst way to discover a problem.
            int pkgs = (int) Math.max(0, SystemMysql84.count(SystemApi.out("find \"$1\"/pkg -name '*.pkg' 2>/dev/null | wc -l", dir)));
            String reason;
            boolean complete = false;
            long filesNow = -1, bytesNow = -1;
            if (!SystemApi.run("test -d \"$1\"/datadir", dir)) {
                reason = I18n.tr("server.w.mysql84Backups.1");
            } else if (!java.nio.file.Files.exists(org.daemoxcp.web.system.LegacyNames.either(java.nio.file.Path.of(dir), "packages.txt", "pacchetti.txt"))) {
                reason = I18n.tr("server.w.mysql84Backups.2");
            } else if (!SystemApi.run("test -f \"$1\"/datadir/ibdata1", dir)) {
                reason = I18n.tr("server.w.mysql84Backups.3");
            } else if (!SystemApi.run("test -f \"$1\"/manifest.txt", dir)) {
                reason = I18n.tr("server.w.mysql84Backups.4");
            } else {
                long expectedFiles = -1, expectedBytes = -1;
                String[] manifest = SystemApi.out("cat \"$1\"/manifest.txt 2>/dev/null", dir).split("\n");
                if (manifest.length >= 2) { expectedFiles = SystemMysql84.count(manifest[0]); expectedBytes = SystemMysql84.count(manifest[1]); }
                filesNow = Mysql84Preflight.countFiles(dir + "/datadir");
                bytesNow = Mysql84Preflight.logicalBytes(dir + "/datadir");
                if (filesNow < 0 || bytesNow < 0) {
                    reason = I18n.tr("server.w.my84.copyNotRead");
                } else if (expectedFiles < 0 || expectedBytes < 0) {
                    reason = I18n.tr("server.w.my84.fingerprintNotRead");
                } else if (expectedFiles > 0 && filesNow == expectedFiles && bytesNow == expectedBytes) {
                    complete = true;
                    reason = I18n.tr("server.w.mysql84Backups.5", java.util.Map.of("filesNow", String.valueOf(filesNow), "p", String.valueOf((bytesNow / 1024 / 1024)), "pkgs", String.valueOf(pkgs)));
                } else {
                    reason = I18n.tr("server.w.mysql84Backups.6", java.util.Map.of("filesNow", String.valueOf(filesNow), "bytesNow", String.valueOf(bytesNow), "expectedFiles", String.valueOf(expectedFiles), "expectedBytes", String.valueOf(expectedBytes)));
                }
            }
            long mb = bytesNow > 0 ? bytesNow / 1024 / 1024
                                  : SystemMysql84.count(SystemApi.out("du -sm \"$1\" 2>/dev/null | awk '{print $1}'", dir));
            arr.put(new JSONObject().put("id", t).put("path", dir).put("sizeMb", mb < 0 ? JSONObject.NULL : mb)
                    .put("usable", complete).put("pkgFiles", pkgs).put("state", reason));
        }
        return new JSONObject().put("success", true).put("backups", arr)
                .put("root", root);
    }

    /** The id of a copy is a date-time: anything else does not get into a command. */
    private static boolean validBackupId(String id) {
        return id != null && id.matches("[0-9]{8}-[0-9]{6}");
    }

    /**
     * The copy {@code dir} measured before it is put back: its files, their bytes, and 1 when they match its fingerprint
     * (0 when it has none, a copy of an earlier panel). Refused, never 0 in their place, when the copy or its
     * fingerprint cannot be read: until 18/12/2026 both were 0 then, they matched, and the copy went back unverified.
     */
    static long[] verifiedCopy(String dir) {
        long filesNow = Mysql84Preflight.countFiles(dir + "/datadir"), bytesNow = Mysql84Preflight.logicalBytes(dir + "/datadir");
        if (filesNow < 0 || bytesNow < 0) {
            throw new IllegalStateException("the copy could not be read to measure it: restoring it unverified could "
                    + "put incomplete data in service");
        }
        if (!SystemApi.run("test -f \"$1\"/manifest.txt", dir)) return new long[] { filesNow, bytesNow, 0 };
        String[] manifest = SystemApi.out("cat \"$1\"/manifest.txt 2>/dev/null", dir).split("\n");
        long expectedFiles = manifest.length >= 1 ? SystemMysql84.count(manifest[0]) : -1;
        long expectedBytes = manifest.length >= 2 ? SystemMysql84.count(manifest[1]) : -1;
        if (expectedFiles < 0 || expectedBytes < 0) {
            throw new IllegalStateException("the copy's fingerprint (manifest.txt) could not be read: restoring "
                    + "it unverified could put incomplete data in service");
        }
        if (filesNow != expectedFiles || bytesNow != expectedBytes) {
            throw new IllegalStateException("the copy does not match its own fingerprint: "
                    + filesNow + " files / " + bytesNow + " bytes against " + expectedFiles + " / "
                    + expectedBytes + ". Restoring it would put incomplete data in service.");
        }
        return new long[] { filesNow, bytesNow, 1 };
    }

    /**
     * Going back to 8.0. Possible ONLY thanks to the cold copy: an in-place downgrade does not
     * exist, 8.4 has already rewritten the data dictionary. The 8.4 data dictionary is not
     * deleted but set aside, so this step is reversible too.
     */
    private static void runMysql84RollbackJob(KafkaJob job, String backupId) {
        job.status = "running";
        final int TOTAL = 8;
        java.util.List<String> conn = new java.util.ArrayList<>();
        java.util.Set<String> runningBefore = new java.util.HashSet<>();
        try {
            String dir = MYSQL84_BACKUP_ROOT + "/" + backupId;
            job.appendLog("=== " + I18n.tr("server.w.rb.title", java.util.Map.of("id", String.valueOf(backupId))) + " ===");
            job.setProgress(1, TOTAL);
            job.appendLog(I18n.tr("server.w.runMysql84RollbackJob.1", java.util.Map.of("total", String.valueOf(TOTAL))));
            if (!SystemApi.run("test -d \"$1\"/datadir", dir)) {
                throw new IllegalStateException("there is no data folder in " + dir + ": the copy cannot be used");
            }
            // The copy is checked again against the fingerprint taken when it was made, not by
            // looking at how much it weighs: it is the step where trusting a damaged copy means
            // putting an inconsistent database back into service. Here the check is the last
            // defense, after the one in the "Copies" section: whoever gets to restoring does it
            // in an emergency, and that is where the checks must be, not be skipped.
            long[] measured = verifiedCopy(dir);
            long filesNow = measured[0], bytesNow = measured[1];
            if (measured[2] == 1) {
                job.appendLog(I18n.tr("server.w.runMysql84RollbackJob.2", java.util.Map.of("filesNow", String.valueOf(filesNow), "p", String.valueOf((bytesNow / 1024 / 1024)))));
            } else {
                job.appendLog(I18n.tr("server.w.runMysql84RollbackJob.3", java.util.Map.of("filesNow", String.valueOf(filesNow), "p", String.valueOf((bytesNow / 1024 / 1024)))));
            }
            // Only where the copy was taken, checked against my.cnf's [mysqld] and the running MySQL (security review
            // 01/12/2026, F44): until then the folder came from any datadir line of my.cnf, which an administrator
            // writes, and root moved everything in it aside and gave it to mysql.
            String[] recorded = SystemApi.out("cat \"$1\"/manifest.txt 2>/dev/null", dir).split("\n");
            String dataDir = SystemMysql84.rollbackDataDir(recorded.length >= 3 ? recorded[2].strip() : "");
            // Both moves are mysql's (#283), so what it could not move is said now, with MySQL still running. A copy
            // made by an earlier panel (by root) with an entry of someone else's came from a data folder where someone
            // had put a link: restored and given to mysql, it was how mysql read any file of the system.
            MysqlDataCopy.Outcome passable = MysqlDataCopy.passable(MYSQL84_BACKUP_ROOT, dir);
            if (!passable.ok()) throw new IllegalStateException(passable.error());
            MysqlDataCopy.Survey dataSurvey = MysqlDataCopy.survey(dataDir);
            String refusal = MysqlDataCopy.restoreRefusal(dir + "/datadir", MysqlDataCopy.survey(dir + "/datadir"), dataDir, dataSurvey);
            if (!refusal.isEmpty()) throw new IllegalStateException(refusal);
            if (!dataSurvey.skipped().isEmpty())
                job.appendLog("    " + I18n.tr("server.w.my84.leftInPlace", java.util.Map.of("list", String.join(", ", dataSurvey.skipped()))));

            // Which packages were there before: written by the migration, not guessed here.
            String srvOrig = "", cliOrig = "";
            // "pacchetti.txt": a copy made before 24/11/2026 (r26)
            for (String l : SystemApi.out("cat \"$1\" 2>/dev/null",
                    org.daemoxcp.web.system.LegacyNames.either(java.nio.file.Path.of(dir), "packages.txt", "pacchetti.txt").toString()).split("\n")) {
                String t = l.trim();
                if (!SystemApi.validPkg(t)) continue;
                if (t.endsWith("-server")) srvOrig = t;
                else if (t.endsWith("-client")) cliOrig = t;
            }
            if (srvOrig.isEmpty()) {
                throw new IllegalStateException("packages.txt is missing in " + dir + ": the version to go back to "
                        + "is unknown. Copy made by an earlier version of the panel.");
            }
            job.appendLog("    " + I18n.tr("server.w.rb.version", java.util.Map.of("v", String.valueOf(srvOrig + (cliOrig.isEmpty() ? "" : " + " + cliOrig)))));
            long pkgs = SystemMysql84.count(SystemApi.out("find \"$1\"/pkg -name '*.pkg' 2>/dev/null | wc -l", dir));
            job.appendLog("    " + I18n.tr("server.w.rb.kept", java.util.Map.of("n", SystemMysql84.shown(pkgs))));

            job.setProgress(2, TOTAL);
            job.appendLog(I18n.tr("server.w.runMysql84UpgradeJob.7", java.util.Map.of("total", String.valueOf(TOTAL))));
            conn = Mysql84Upgrade.activeConnectors();
            Mysql84Upgrade.pauseConnectors(job, conn, true);

            job.setProgress(3, TOTAL);
            job.appendLog("[3/" + TOTAL + "] " + I18n.tr("server.w.my84.stopping"));
            // The services running before MySQL is stopped, so that the end tells one that went down from one that was
            // never running (as the move does, 18/12/2026).
            for (String s : SystemApi.SERVICES) if (SystemApi.run("service \"$1\" status", s)) runningBefore.add(s);
            SystemApi.run("service mysql-server stop");
            if (!Mysql84Upgrade.waitMysqlStopped(job, 180)) {
                throw new IllegalStateException("MySQL did not stop: the data is not touched while the server runs");
            }

            job.setProgress(4, TOTAL);
            job.appendLog(I18n.tr("server.w.runMysql84RollbackJob.4", java.util.Map.of("total", String.valueOf(TOTAL))));
            // The CONTENTS are moved, not the folder. Renaming the data folder
            // would fail if it were a filesystem of its own (a separate ZFS dataset,
            // something far from rare for /var/db/mysql), and going back would stop
            // right when it is needed. This way it works in both cases.
            // Both moves by mysql (#283): writing over leftover data would produce an inconsistent database, so the
            // copy is restored only if every entry of mysql's left the data folder.
            String discarded = dataDir + ".84-discarded-" + backupId;
            MysqlDataCopy.Outcome aside = MysqlDataCopy.moveAside(dataDir, discarded);
            if (!aside.ok()) throw new IllegalStateException(aside.error() + ": stopping here, nothing was restored");
            job.appendLog(I18n.tr("server.w.runMysql84RollbackJob.5", java.util.Map.of("discarded", String.valueOf(discarded))));

            job.setProgress(5, TOTAL);
            job.appendLog(I18n.tr("server.w.runMysql84RollbackJob.6", java.util.Map.of("total", String.valueOf(TOTAL))));
            MysqlDataCopy.Outcome back = MysqlDataCopy.moveEntries(dir + "/datadir", dataDir);
            if (!back.ok()) {
                throw new IllegalStateException("the restore failed: " + back.error() + ". The 8.4 data is in " + discarded
                        + " and what is left of the 8.0 copy in " + dir + "/datadir: no data is lost, but do not start MySQL.");
            }
            // ibdata1 is the InnoDB system tablespace: if it is missing, what was restored
            // is not a data folder but something else, and starting MySQL on top of it would
            // be a disaster.
            if (!SystemApi.run("test -f \"$1\"/ibdata1", dataDir)) {
                throw new IllegalStateException(dataDir + "/ibdata1 is missing after the restore: "
                        + "the restore failed. The 8.4 data is in " + discarded
                        + " and the 8.0 copy in " + dir + "/datadir: no data is lost, but do not start MySQL.");
            }
            // No owner is given afterwards (#283): mysql moved only what was its own. Until then every restored file was
            // given to mysql, and a file of someone else's that a copy made by root held became mysql's.
            job.appendLog(I18n.tr("server.w.runMysql84RollbackJob.7"));

            job.setProgress(6, TOTAL);
            job.appendLog("[6/" + TOTAL + "] " + I18n.tr("server.w.rb.packages"));
            SystemApi.run("pkg unlock -y mysql84-server");
            SystemApi.run("pkg unlock -y mysql84-client");
            String del = SystemApi.out("pkg delete -f -y mysql84-server mysql84-client 2>&1");
            for (String l : del.split("\n")) if (!l.trim().isEmpty()) job.appendLog("    " + l);
            String ins;
            if (pkgs > 0) {
                job.appendLog(I18n.tr("server.w.runMysql84RollbackJob.8"));
                // The files are searched for, not assumed to be where pkg fetch put them: if the
                // path did not match, the glob would find nothing and pkg add would fail right
                // when you are trying to get the database back on its feet.
                ins = SystemApi.out("pkg add $(find \"$1\"/pkg -name '*.pkg' | tr '\\n' ' ') 2>&1", dir);
            } else {
                job.appendLog(I18n.tr("server.w.runMysql84RollbackJob.9"));
                ins = SystemApi.out("pkg install -y \"$@\" 2>&1", SystemMysql84.named(srvOrig, cliOrig));
            }
            for (String l : ins.split("\n")) if (!l.trim().isEmpty()) job.appendLog("    " + l);
            if (!SystemApi.run("pkg info -e \"$1\"", srvOrig)) {
                throw new IllegalStateException(srvOrig + " is not installed: see the log above");
            }
            if (SystemApi.run("test -f \"$1\"/my.cnf", dir)) {
                SystemApi.run("cp -p \"$1\"/my.cnf \"$2\"", dir, SystemApi.MYCNF);
                SystemApi.run("chmod 644 " + SystemApi.MYCNF);
                job.appendLog(I18n.tr("server.w.runMysql84RollbackJob.10"));
            }

            job.setProgress(7, TOTAL);
            job.appendLog(I18n.tr("server.w.runMysql84RollbackJob.11", java.util.Map.of("total", String.valueOf(TOTAL))));
            SystemApi.run("service mysql-server start");
            if (!Mysql84Upgrade.waitMysqlReady(job, 300)) {
                throw new IllegalStateException("8.0 does not start again: see " + SystemMysql84.mysqlErrorLog());
            }
            String v = SystemMysql84.mysqlOut("SELECT VERSION();");
            job.appendLog("    " + I18n.tr("server.w.rb.active", java.util.Map.of("v", String.valueOf(v))));
            if (!v.startsWith("8.0")) job.appendLog("    " + I18n.tr("server.w.rb.not80"));
            // A package not found (an empty name) is left out, as the line of before had nothing there.
            SystemApi.run("pkg lock -y \"$@\"", SystemMysql84.named(SystemMysql84.mysqlPkg("server")));
            SystemApi.run("pkg lock -y \"$@\"", SystemMysql84.named(SystemMysql84.mysqlPkg("client")));

            job.setProgress(8, TOTAL);
            job.appendLog(I18n.tr("server.w.runMysql84RollbackJob.12", java.util.Map.of("total", String.valueOf(TOTAL))));
            Mysql84Upgrade.pauseConnectors(job, conn, false);
            for (String s : SystemApi.SERVICES) {
                job.appendLog("    " + s + ": " + (SystemApi.run("service \"$1\" status", s) ? I18n.tr("server.w.active")
                        : runningBefore.contains(s) ? I18n.tr("server.w.runMysql84UpgradeJob.33") : I18n.tr("server.w.my84.notRunningBefore")));
            }
            job.status = "completed";
            job.appendLog("");
            job.appendLog("=== " + I18n.tr("server.w.rb.done", java.util.Map.of("v", String.valueOf(v))) + " ===");
            job.appendLog(I18n.tr("server.w.runMysql84RollbackJob.13", java.util.Map.of("discarded", String.valueOf(discarded))));
        } catch (Exception e) {
            job.status = "error";
            job.errorMessage = e.getMessage();
            job.appendLog(I18n.tr("server.w.runMysql84UpgradeJob.37", java.util.Map.of("message", String.valueOf(e.getMessage()))));
            if (!conn.isEmpty()) Mysql84Upgrade.pauseConnectors(job, conn, false);
        } finally {
            job.endTime = System.currentTimeMillis();
        }
    }
}
