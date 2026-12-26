package org.daemoxcp.web.handlers.system;

import org.daemoxcp.web.i18n.I18n;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The checks before the move to MySQL 8.4: the version, the space, the connectors, the configuration.
 *
 * <p>Split out of {@link SystemMysql84} (CLASS-SPLIT.md, stage 4).
 */
final class Mysql84Preflight {

    private Mysql84Preflight() {}

    /** The action "mysql84_preflight". */
    static JSONObject actionMysql84Preflight(SystemCall call) throws Exception {
        JSONObject resp;
        resp = mysql84Preflight(); return resp;
    }

    /**
     * How many files and how many LOGICAL bytes a tree contains. They are counted this
     * way and not with "du" because du reports the ALLOCATED blocks: on ZFS allocation
     * happens at the commit of the transaction group, so right after a big copy du reports
     * a fraction of the truth and a check based on it rejects copies that succeeded
     * perfectly. stat reads the size declared by the inode, which is exact right away and
     * is not affected by compression either.
     */
    static long countFiles(String dir) {
        long[] tree = measure(dir);
        return tree == null ? -1 : tree[0];
    }

    static long logicalBytes(String dir) {
        long[] tree = measure(dir);
        return tree == null ? -1 : tree[1];
    }

    /**
     * The files and their bytes under {@code dir}, by one find; null when find did not read all of it. Until 18/12/2026
     * a find that failed counted 0 files (its errors were thrown away and wc counted nothing), so a copy and a
     * fingerprint both unread were "the same".
     */
    static long[] measure(String dir) {
        org.daemoxcp.web.util.Shell.Result r = org.daemoxcp.web.util.Shell.run(SystemApi.commandLimit(),
                "/usr/bin/find", dir, "-type", "f", "-exec", "/usr/bin/stat", "-f", "%z", "{}", "+");
        if (!r.success()) return null;
        long files = 0, bytes = 0;
        for (String l : r.output().split("\n")) {
            String size = l.strip();
            if (size.isEmpty()) continue;
            if (!size.matches("[0-9]{1,18}")) return null;
            files++;
            bytes += Long.parseLong(size);
        }
        return new long[] { files, bytes };
    }

    /**
     * Preliminary checks. All read-only: it touches neither packages nor data.
     * A single "block" outcome prevents the migration, and that is intended: each of those
     * cases would end with the database stopped and no version to go back to.
     */
    static JSONObject mysql84Preflight() {
        JSONObject r = new JSONObject();
        JSONArray checks = new JSONArray();
        boolean block = false, alreadyDone = false;

        // --- 1. Where we start from ---
        String srvPkg = SystemMysql84.mysqlPkg("server"), cliPkg = SystemMysql84.mysqlPkg("client");
        if (srvPkg.isEmpty()) {
            SystemApi.addCheck(checks, "pkg", I18n.tr("server.w.mysql84Preflight.1"), "block",
                    I18n.tr("server.w.mysql84Preflight.2"));
            block = true;
        } else if (srvPkg.equals("mysql84-server")) {
            // Once the migration is done these checks stay useful as the health status of
            // the database, but they must be stated in the past tense: describing things
            // already done in the future tense leaves the doubt that the panel did not notice
            // it did them.
            alreadyDone = true;
            SystemApi.addCheck(checks, "pkg", I18n.tr("server.w.mysql84Preflight.1"), "ok",
                    I18n.tr("server.w.mysql84Preflight.3", java.util.Map.of("srvPkg", String.valueOf(srvPkg))));
        } else {
            String v = SystemApi.out("pkg query %v \"$1\" 2>/dev/null", srvPkg);
            SystemApi.addCheck(checks, "pkg", I18n.tr("server.w.mysql84Preflight.1"), "ok",
                    I18n.tr("server.w.my84.replaced", java.util.Map.of("pkgs", String.valueOf(srvPkg + " " + v + (cliPkg.isEmpty() ? "" : " + " + cliPkg)))));
        }
        r.put("srvPkg", srvPkg).put("cliPkg", cliPkg);

        // --- 2. The target really exists in the repository ---
        String srv84 = SystemApi.out("pkg rquery %v mysql84-server 2>/dev/null");
        String cli84 = SystemApi.out("pkg rquery %v mysql84-client 2>/dev/null");
        if (srv84.isEmpty() || cli84.isEmpty()) {
            SystemApi.addCheck(checks, "target", I18n.tr("server.w.mysql84Preflight.4"), "block",
                    I18n.tr("server.w.mysql84Preflight.5"));
            block = true;
        } else {
            SystemApi.addCheck(checks, "target", I18n.tr("server.w.mysql84Preflight.4"), "ok",
                    alreadyDone ? I18n.tr("server.w.mysql84Preflight.6", java.util.Map.of("srv84", String.valueOf(srv84), "cli84", String.valueOf(cli84)))
                             : I18n.tr("server.w.mysql84Preflight.7", java.util.Map.of("srv84", String.valueOf(srv84), "cli84", String.valueOf(cli84))));
            r.put("target84", srv84);
        }

        // --- 3. Is the running binary the one from the package? ---
        boolean su = SystemApi.run("service mysql-server status");
        String runVer = su ? SystemMysql84.mysqlOut("SELECT VERSION();") : "";
        if (!su) {
            SystemApi.addCheck(checks, "running", I18n.tr("server.w.my84.running"), "block",
                    I18n.tr("server.w.mysql84Preflight.8"));
            block = true;
        } else if (runVer.isEmpty()) {
            SystemApi.addCheck(checks, "running", I18n.tr("server.w.my84.running"), "block",
                    I18n.tr("server.w.mysql84Preflight.9"));
            block = true;
        } else {
            String pkgVer = SystemApi.out("pkg query %v \"$1\" 2>/dev/null", srvPkg);
            // The running server against the mysqld on the disk, which says its own version; the package's only when the
            // binary does not answer. 12/12/2026: mysql84-server 8.4.13.1 has a mysqld that says 8.4.13, and the package's
            // version read as a prefix of the running one ("8.4.13".startsWith("8.4.13.1")) blocked every clean install.
            String disk = org.daemoxcp.web.system.SoftwareVersions.mysqldSays(SystemApi.out("\"$1\" --version 2>/dev/null", Mysql84Upgrade.mysqldBin()));
            String installed = disk != null ? disk : org.daemoxcp.web.system.SoftwareVersions.upstream(pkgVer);
            if (!org.daemoxcp.web.system.SoftwareVersions.sameRelease(runVer, installed)) {
                SystemApi.addCheck(checks, "running", I18n.tr("server.w.my84.running"), "block",
                        I18n.tr("server.w.mysql84Preflight.10", java.util.Map.of("runVer", String.valueOf(runVer), "pkgVer", String.valueOf(pkgVer))));
                block = true;
            } else {
                SystemApi.addCheck(checks, "running", I18n.tr("server.w.my84.running"), "ok",
                        I18n.tr("server.w.mysql84Preflight.11", java.util.Map.of("runVer", String.valueOf(runVer), "pkgVer", String.valueOf(pkgVer))));
            }
            r.put("runningVersion", runVer);
        }

        // --- 4. my.cnf: options that 8.4 no longer knows ---
        JSONArray removed = SystemApi.mycnfRemovedIn84();
        if (removed.length() > 0) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < removed.length(); i++) {
                sb.append(removed.getJSONObject(i).getString("option")).append(" ");
            }
            SystemApi.addCheck(checks, "mycnf", I18n.tr("server.w.mysql84Preflight.12"), "block",
                    I18n.tr("server.w.mysql84Preflight.13", java.util.Map.of("length", String.valueOf(removed.length()), "p", String.valueOf(sb.toString().trim()))));
            block = true;
        } else {
            SystemApi.addCheck(checks, "mycnf", I18n.tr("server.w.mysql84Preflight.12"), "ok",
                    I18n.tr("server.w.mysql84Preflight.14"));
        }
        r.put("mycnfIssues", removed);

        // --- 5. Accounts that would use a plugin now turned off ---
        // From 8.4 mysql_native_password is no longer active by default: whoever uses it
        // can no longer get in. It is the most silent breakage of the whole migration,
        // because it does not show until a service tries to connect.
        JSONArray nativeUsers = new JSONArray();
        if (su && !runVer.isEmpty()) {
            String o = SystemMysql84.mysqlOut("SELECT CONCAT(user,'@',host) FROM mysql.user WHERE plugin='mysql_native_password';");
            for (String l : o.split("\n")) if (!l.trim().isEmpty()) nativeUsers.put(l.trim());
        }
        if (nativeUsers.length() > 0) {
            SystemApi.addCheck(checks, "auth", I18n.tr("server.w.mysql84Preflight.15"), "warn",
                    alreadyDone
                    ? I18n.tr("server.w.my84.nativeStill", java.util.Map.of("n", String.valueOf(nativeUsers.length()), "list", String.valueOf(String.join(", ", SystemMysql84.jsonArrayToList(nativeUsers)))))
                    : I18n.tr("server.w.my84.nativeWill", java.util.Map.of("n", String.valueOf(nativeUsers.length()), "list", String.valueOf(String.join(", ", SystemMysql84.jsonArrayToList(nativeUsers))))));
        } else {
            SystemApi.addCheck(checks, "auth", I18n.tr("server.w.mysql84Preflight.15"), "ok",
                    I18n.tr("server.w.mysql84Preflight.16"));
        }
        r.put("nativePasswordUsers", nativeUsers);

        // --- 6. Space for the cold copy ---
        // Here du is the RIGHT measure and must be kept: the question is "how much space is
        // needed", not "how much content there is". du reports the occupied blocks, that is
        // already net of ZFS compression - exactly how much the copy would take. To verify that
        // a copy is complete, stat is needed instead: see countFiles/logicalBytes.
        String dataDir;
        try {
            // The one MySQL uses, a folder of mysql's under /var/db (security review 01/12/2026, F44): it is copied as root.
            dataDir = SystemMysql84.checkedDataDir();
            if (!SystemMysql84.dataDirIsMysqls(dataDir))
                throw new IllegalStateException(I18n.tr("server.mysql.dataDirNotMysqls", java.util.Map.of("dir", dataDir)));
        } catch (IllegalStateException e) {
            SystemApi.addCheck(checks, "datadir", I18n.tr("server.w.mysql84Preflight.datadir"), "block", e.getMessage());
            dataDir = null;
            block = true;
        }
        long dirKb = dataDir == null ? -1 : SystemMysql84.count(SystemApi.out("du -sk \"$1\" 2>/dev/null | awk '{print $1}'", dataDir));
        String backupParent = Mysql84Backups.MYSQL84_BACKUP_ROOT.substring(0, Mysql84Backups.MYSQL84_BACKUP_ROOT.lastIndexOf('/'));
        long freeKb = SystemMysql84.count(SystemApi.out("df -k \"$1\" 2>/dev/null | tail -1 | awk '{print $4}'", backupParent));
        long neededKb = (long) (dirKb * 1.15) + 512L * 1024L;
        if (dirKb <= 0) {
            SystemApi.addCheck(checks, "space", I18n.tr("server.w.mysql84Preflight.17"), "block",
                    I18n.tr("server.w.mysql84Preflight.18", java.util.Map.of("dataDir", String.valueOf(dataDir))));
            block = true;
        } else if (freeKb < 0) {
            // Not read: until 18/12/2026 it was 0, and the check said "there are 0 MB free".
            SystemApi.addCheck(checks, "space", I18n.tr("server.w.mysql84Preflight.17"), "block",
                    I18n.tr("server.w.my84.freeNotRead", java.util.Map.of("dir", backupParent)));
            block = true;
        } else if (freeKb < neededKb) {
            SystemApi.addCheck(checks, "space", I18n.tr("server.w.mysql84Preflight.17"), "block",
                    I18n.tr("server.w.mysql84Preflight.19", java.util.Map.of("p", String.valueOf((neededKb / 1024)), "p2", String.valueOf((freeKb / 1024)))));
            block = true;
        } else {
            SystemApi.addCheck(checks, "space", I18n.tr("server.w.mysql84Preflight.17"), "ok",
                    alreadyDone ? I18n.tr("server.w.mysql84Preflight.20", java.util.Map.of("dataDir", String.valueOf(dataDir), "p", String.valueOf((dirKb / 1024)), "p2", String.valueOf((freeKb / 1024)), "mysql84BackupRoot", String.valueOf(Mysql84Backups.MYSQL84_BACKUP_ROOT)))
                             : I18n.tr("server.w.my84.spaceOk", java.util.Map.of("dir", String.valueOf(dataDir), "used", String.valueOf(dirKb / 1024), "free", String.valueOf(freeKb / 1024), "root", String.valueOf(Mysql84Backups.MYSQL84_BACKUP_ROOT))));
        }
        r.put("dataDir", dataDir).put("dataDirMb", dirKb < 0 ? JSONObject.NULL : dirKb / 1024)
                .put("freeMb", freeKb < 0 ? JSONObject.NULL : freeKb / 1024);

        // --- 7. Who depends on the MySQL client ---
        // A normal pkg delete would take them away too. -f is used on purpose, and this list
        // is what will be checked again at the end to prove they are still there.
        JSONArray dependents = new JSONArray();
        if (!cliPkg.isEmpty()) {
            // %rn and not %ro: the NAMES of the dependent packages are needed, because they are
            // the ones checked again at the end with "pkg info -e". With %ro you would get the
            // origins (databases/php84-pdo_mysql) and every final check would always fail,
            // reporting as lost packages that are perfectly installed.
            for (String l : SystemApi.out("pkg query %rn \"$1\" 2>/dev/null", cliPkg).split("\n")) {
                String n = l.trim();
                if (!SystemApi.validPkg(n)) continue;
                // The two packages we are removing on purpose are NOT collateral
                // damage: mysql80-server depends on mysql80-client, and including it here
                // would make the final check of every successful migration fail.
                if (n.equals(srvPkg) || n.equals(cliPkg)) continue;
                dependents.put(n);
            }
        }
        SystemApi.addCheck(checks, "dependencies", I18n.tr("server.w.mysql84Preflight.21"), dependents.length() > 0 ? "warn" : "ok",
                dependents.length() == 0
                ? (alreadyDone ? I18n.tr("server.w.my84.noDepsDone", java.util.Map.of("pkg", String.valueOf(cliPkg)))
                            : I18n.tr("server.w.my84.noDeps", java.util.Map.of("pkg", String.valueOf(cliPkg))))
                : I18n.tr("server.w.my84.deps", java.util.Map.of("n", String.valueOf(dependents.length()), "pkg", String.valueOf(cliPkg), "list", String.valueOf(String.join(", ", SystemMysql84.jsonArrayToList(dependents)))))
                  + (alreadyDone ? "" : " " + I18n.tr("server.w.my84.depsKept")));
        r.put("dependents", dependents);

        // --- 8. Names that become reserved words in 8.4 ---
        JSONArray reserved = new JSONArray();
        if (su && !runVer.isEmpty()) {
            String excluded = "'information_schema','performance_schema','mysql','sys'";
            String newReserved = "'MANUAL','PARALLEL','QUALIFY','TABLESAMPLE'";
            String t = SystemMysql84.mysqlOut("SELECT CONCAT(table_schema,'.',table_name) FROM information_schema.tables "
                    + "WHERE UPPER(table_name) IN (" + newReserved + ") AND table_schema NOT IN (" + excluded + ");");
            for (String l : t.split("\n")) if (!l.trim().isEmpty()) reserved.put(I18n.tr("server.w.my84.table", java.util.Map.of("n", String.valueOf(l.trim()))));
            String c = SystemMysql84.mysqlOut("SELECT CONCAT(table_schema,'.',table_name,'.',column_name) FROM information_schema.columns "
                    + "WHERE UPPER(column_name) IN (" + newReserved + ") AND table_schema NOT IN (" + excluded + ");");
            for (String l : c.split("\n")) if (!l.trim().isEmpty()) reserved.put(I18n.tr("server.w.my84.column", java.util.Map.of("n", String.valueOf(l.trim()))));
        }
        SystemApi.addCheck(checks, "reserved", I18n.tr("server.w.mysql84Preflight.22"), reserved.length() > 0 ? "warn" : "ok",
                reserved.length() == 0
                ? I18n.tr("server.w.mysql84Preflight.23")
                : I18n.tr("server.w.my84.reserved", java.util.Map.of("n", String.valueOf(reserved.length()), "list", String.valueOf(String.join(", ", SystemMysql84.jsonArrayToList(reserved))))));
        r.put("reservedWords", reserved);

        // --- 9. CDC: what will be paused and resumed ---
        java.util.List<String> conn = Mysql84Upgrade.activeConnectors();
        if (PackageUpgrade.withKafka()) SystemApi.addCheck(checks, "cdc", I18n.tr("server.w.my84.cdc"), "ok",
                conn.isEmpty() ? (alreadyDone ? I18n.tr("server.w.mysql84Preflight.24")
                                           : I18n.tr("server.w.mysql84Preflight.25"))
                : alreadyDone ? I18n.tr("server.w.my84.cdcDone", java.util.Map.of("n", String.valueOf(conn.size()), "list", String.valueOf(String.join(", ", conn))))
                           : I18n.tr("server.w.my84.cdcPause", java.util.Map.of("n", String.valueOf(conn.size()), "list", String.valueOf(String.join(", ", conn)))));
        r.put("connectors", new JSONArray(conn));

        // --- 10. Snapshot to compare again at the end of the migration ---
        long schemas = -1, tables = -1;
        if (su && !runVer.isEmpty()) {
            schemas = SystemMysql84.count(SystemMysql84.mysqlOut("SELECT COUNT(*) FROM information_schema.schemata;"));
            tables = SystemMysql84.count(SystemMysql84.mysqlOut("SELECT COUNT(*) FROM information_schema.tables "
                    + "WHERE table_schema NOT IN ('information_schema','performance_schema','mysql','sys');"));
        }
        // Both read, or the inventory is not read (information_schema is always one schema): never 0 in its place.
        boolean counted = schemas > 0 && tables >= 0;
        SystemApi.addCheck(checks, "inventory", I18n.tr("server.w.mysql84Preflight.26"), counted ? "ok" : "warn",
                counted ? (alreadyDone ? I18n.tr("server.w.my84.inventory", java.util.Map.of("s", String.valueOf(schemas), "t", String.valueOf(tables)))
                                       : I18n.tr("server.w.mysql84Preflight.27", java.util.Map.of("schemas", String.valueOf(schemas), "tables", String.valueOf(tables))))
                           : (alreadyDone ? I18n.tr("server.w.mysql84Preflight.28")
                                       : I18n.tr("server.w.mysql84Preflight.29")));
        r.put("schemaCount", counted ? schemas : JSONObject.NULL).put("tableCount", counted ? tables : JSONObject.NULL);

        // --- 11. Is the panel ready for 8.4? ---
        SystemApi.addCheck(checks, "panel", I18n.tr("server.w.mysql84Preflight.30"), "ok",
                alreadyDone ? I18n.tr("server.w.my84.panelDone")
                         : I18n.tr("server.w.my84.panelReady"));

        r.put("success", true).put("checks", checks)
         .put("alreadyDone", alreadyDone).put("canProceed", !block && !alreadyDone).put("blocked", block);
        return r;
    }
}
